package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import com.vitorpamplona.quartz.nip10Notes.TextNoteEvent
import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.ByteVector64
import fr.acinq.bitcoin.Crypto
import fr.acinq.bitcoin.XonlyPublicKey
import fr.acinq.bitcoin.crypto.confederation.ConfederationConfirmationCertificate
import fr.acinq.bitcoin.crypto.confederation.ConfederationKeyState
import fr.acinq.bitcoin.crypto.confederation.ConfederationRecoveryPackage
import fr.acinq.bitcoin.crypto.confederation.ConfederationRoleId
import fr.acinq.bitcoin.crypto.confederation.ConfederationRoster
import fr.acinq.bitcoin.crypto.confederation.ConfederationShare
import fr.acinq.bitcoin.crypto.confederation.ConfederationSigner
import fr.acinq.bitcoin.crypto.confederation.ConfederationSignerSelection
import fr.acinq.bitcoin.crypto.confederation.ConfederationSigning
import fr.acinq.bitcoin.crypto.confederation.ConfederationSigningSession
import fr.acinq.bitcoin.crypto.confederation.ConfederationTweak
import fr.acinq.bitcoin.utils.Either
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.Confederation
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import mobi.giza.compose.database.model.ConfederationEvent
import mobi.giza.compose.database.model.ConfederationSigningAttempt
import mobi.giza.compose.database.model.ConfederationSigningHeard
import mobi.giza.compose.database.model.ConfederationSigningMessage
import mobi.giza.compose.database.model.ConfederationSigningStage
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.confederation.ConfederationCharterEvent
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.confederation.ConfederationProfileStatements
import mobi.giza.compose.nostr.confederation.ConfederationRitualEvents
import mobi.giza.compose.nostr.confederation.ConfederationRosterBuilder
import mobi.giza.compose.nostr.confederation.ConfederationRosterBuilder.Plan
import mobi.giza.compose.nostr.confederation.ConfederationSigningEvents

/**
 * A confederation signing an event as itself, one person per device (docs/confederation.md,
 * Phase 14), over upstream's Option A signing, in the confederation's own Marmot room.
 *
 * Every role holder is asked, as a FROST member is: approving says this person's roles will sign.
 * The proposer, who coordinates, fixes the selection from the first yeses -- at least `T` groups,
 * at least `t_g` admins in each -- and then each selected role makes a nonce, confirms the
 * transcript and the event, and gives its partial. Everything that takes no secret is computed on
 * every device from the public messages, so each device builds the signature itself and checks it
 * against the room's id before it keeps it.
 *
 * **A signer lives in memory only.** Upstream's state holds a secret nonce that must never be
 * stored, restored or used twice, so [signers] is this process's and nothing else's. A device that
 * restarts after sending a nonce can no longer confirm or sign; it ends the attempt, out loud, and
 * the proposer starts a fresh one under a new session id. That is the opposite of
 * `FrostSigningManager`, which stores its nonce randomness, and it is upstream's rule (F-24).
 *
 * The room signs as its own id: the key's tweaks are `SharedKeyDerivation`'s, as for every keyed
 * room (D10).
 *
 * WARNING: upstream's confederation module is experimental and unaudited. This runs behind
 * `ExperimentalFeatures.confederation`, off in release.
 */
object ConfederationSigningManager {
    private val logger = Logger.withTag("ConfederationSigningManager")
    private val mutex = Mutex()

    /** Live signer states, by user, attempt and role. In memory only, by design. */
    private val signers = mutableMapOf<String, ConfederationSigner>()

    private fun signerKey(user: HexKey, attemptId: String, role: ConfederationRoleId) = "$user/$attemptId/${role.groupId}:${role.adminId}"

    /** The kinds a confederation signs here: its profile, its posts and its charter (Phase 15). */
    val SIGNABLE_KINDS: Set<Kind> = setOf(MetadataEvent.KIND, TextNoteEvent.KIND, ConfederationCharterEvent.KIND)

    const val RESTARTED = "A device restarted while signing, so this attempt cannot finish. Propose it again"

    /** A kind:0 asked for without enough of its groups' vouchers (docs/confederation-profile.md, D5). */
    const val THROUGH_GROUPS = "A confederation's profile changes through its groups, and not enough of them have endorsed this one"

    /** A kind:0 older than one the confederation has already signed: relays would keep the newer. */
    const val SUPERSEDED = "The confederation has signed a newer profile since"

    /** Two attempts over the same kind:0: the one whose id sorts first goes on (D6). */
    const val CROSSED = "Another attempt is signing this change"

    // ---- what a confederation is on this device ------------------------------------------------

    /** Everything this device holds about one confederation, read back from storage. */
    internal class Held(
        val confederation: Confederation,
        val plan: Plan,
        val roster: ConfederationRoster,
        val keyState: ConfederationKeyState,
        val tweaks: List<ConfederationTweak>,
        /** The key it signs as: its id, as an x-only key. */
        val key: XonlyPublicKey,
    )

    /** The key this device's messages for an attempt are signed with. */
    private class Sender(val nostrPrivateKey: ByteArray)

    /**
     * Where [userPublicKey]'s messages about a confederation go (docs/confederation-room-removal.md,
     * D2): the room of every group they hold a seat in that this device holds. Each group's admins
     * carry them on to the other groups (D4).
     */
    private suspend fun roomsFor(database: GizaDatabase, held: Held, userPublicKey: HexKey): List<LocalChatRoom> =
        held.plan.seatsOf(userPublicKey).map { it.group }.distinct()
            .mapNotNull { group -> database.chatRoomDao().findChatRoomById(group)?.takeIf { it.chatRoom.mlsGroupState != null } }

    internal suspend fun held(database: GizaDatabase, confederationId: HexKey): Held? {
        val confederation = database.confederationCeremonyDao().getConfederation(confederationId)
            ?.takeIf(ConfederationFormation::verifies) ?: return null
        val ceremony = database.confederationCeremonyDao().getCeremony(confederation.ceremonyId) ?: return null
        val plan = ConfederationRitualManager.planOf(ceremony) ?: return null
        val roster = (ConfederationRoster.fromData(ByteVector(confederation.roster)) as? Either.Right)?.value ?: return null
        val keyState = (ConfederationKeyState.fromData(ByteVector(confederation.keyState), roster) as? Either.Right)?.value ?: return null
        val derived = SharedKeyDerivation.derive("02${confederation.publicKey}")
        if (derived.hex != confederationId) return null
        return Held(confederation, plan, roster, keyState, derived.tweaks.map { ConfederationTweak(it, isXonly = true) }, derived.publicKey)
    }

    /** Whether this device holds a role in [confederationId], and so can propose and sign for it. */
    suspend fun canSign(database: GizaDatabase, confederationId: HexKey, userPublicKey: HexKey): Boolean =
        held(database, confederationId)?.plan?.seatsOf(userPublicKey)?.isNotEmpty() == true

    /** Why this device would not sign [event] for [held]'s confederation, or null. */
    private suspend fun refusalOf(database: GizaDatabase, held: Held, event: Event): String? =
        basicRefusalOf(held, event) ?: if (event.kind == MetadataEvent.KIND) profileRefusalOf(database, held, event) else null

    /**
     * A kind:0 is signed only on its groups' word: vouchers from at least `T` member groups, each for
     * exactly this kind:0 and not expired, and no newer profile signed since (docs/confederation-profile.md, D5).
     */
    private suspend fun profileRefusalOf(database: GizaDatabase, held: Held, event: Event): String? {
        if (vouchedGroups(database, held, event.id).size < held.plan.proposal.threshold) return THROUGH_GROUPS
        val newest = ConfederationProfileManager.profiles(database, held.confederation.id).newest
        if (newest != null && newest.second != event.id && (newest.first > event.createdAt || (newest.first == event.createdAt && newest.second < event.id))) return SUPERSEDED
        return null
    }

    /** The member groups whose unexpired voucher for [profileId] this device holds. */
    internal suspend fun vouchedGroups(database: GizaDatabase, held: Held, profileId: HexKey, now: Long = Clock.System.now().epochSeconds): Set<HexKey> =
        vouchersFor(database, held, profileId, now).map { it.pubKey }.toSet()

    /** The vouchers for [profileId] this device holds, one per member group, unexpired. */
    internal suspend fun vouchersFor(database: GizaDatabase, held: Held, profileId: HexKey, now: Long = Clock.System.now().epochSeconds): List<Event> =
        database.confederationDao().getEventsForConfederation(held.confederation.id)
            .filter { it.kind == ConfederationKinds.VOUCHER }
            .map { it.toEvent() }
            .filter { voucher ->
                val parsed = ConfederationProfileStatements.parseVoucher(voucher)
                parsed != null && parsed.profileId == profileId && parsed.expiresAt >= now && voucher.pubKey in held.plan.groups
            }
            .distinctBy { it.pubKey }

    private fun basicRefusalOf(held: Held, event: Event): String? = when {
        event.pubKey != held.confederation.id -> "The event is not authored by the confederation"
        event.kind !in SIGNABLE_KINDS -> "A confederation signs only its profile, its posts and its charter here"
        event.kind == ConfederationCharterEvent.KIND && !isTrueCharter(held, event) ->
            "The charter does not name exactly this confederation's groups, under its name"
        event.kind == MetadataEvent.KIND && GroupStatementRefusal.isUnreadableProfile(event.tags, event.content) -> GroupStatementRefusal.REASON
        event.kind == TextNoteEvent.KIND && GroupStatementRefusal.isBlankPost(event.content) -> GroupStatementRefusal.REASON
        EventHasher.hashId(event.pubKey, event.createdAt, event.kind, event.tags, event.content) != event.id -> "The event's id is not the hash of its fields"
        else -> null
    }

    /** A charter names exactly the groups the confederation was formed from, under its name, and its threshold if it says one. */
    private fun isTrueCharter(held: Held, event: Event): Boolean {
        val charter = ConfederationCharterEvent.parse(event) ?: return false
        return charter.groups.toSet() == held.plan.groups.toSet() && charter.name == held.confederation.name &&
            (charter.threshold == null || charter.threshold == held.plan.proposal.threshold)
    }

    /** The charter [held]'s confederation would sign: its groups, under its name. */
    suspend fun charterTemplate(database: GizaDatabase, confederationId: HexKey): Triple<Kind, Array<Array<String>>, String>? {
        val held = held(database, confederationId) ?: return null
        return Triple(
            ConfederationCharterEvent.KIND,
            ConfederationCharterEvent.assembleTags(held.confederation.name, held.plan.groups, held.plan.proposal.threshold),
            ConfederationCharterEvent.content(held.confederation.name, held.plan.groups.size),
        )
    }

    // ---- proposing -------------------------------------------------------------------------

    /** Proposes that [confederationId] sign one event. Proposing is the proposer's approval. */
    suspend fun propose(
        database: GizaDatabase,
        confederationId: HexKey,
        userPublicKey: HexKey,
        kind: Kind,
        tags: Array<Array<String>>,
        content: String,
        nostrPrivateKey: ByteArray,
        createdAt: Long = Clock.System.now().epochSeconds,
        /** For a kind:0: the groups' vouchers it is signed on, carried on the proposal (D5). */
        vouchers: List<Event> = emptyList(),
    ): ConfederationSigningAttempt = mutex.withLock {
        val roomId = confederationId
        val held = held(database, roomId) ?: throw IllegalStateException("This device holds no record of this confederation")
        val sender = Sender(nostrPrivateKey)
        check(held.plan.seatsOf(userPublicKey).isNotEmpty()) { "Only someone who holds a role in the confederation can propose for it" }
        check(roomsFor(database, held, userPublicKey).isNotEmpty()) { "This device holds none of your groups' rooms, so nobody would hear the proposal" }
        val id = EventHasher.hashId(roomId, createdAt, kind, tags, content)
        val event = Event(id, roomId, createdAt, kind, tags, content, "")
        vouchers.forEach { ConfederationProfileManager.recordVoucher(database, it) }
        refusalOf(database, held, event)?.let { throw IllegalArgumentException(it) }

        val attempt = ConfederationSigningAttempt(
            id = RandomInstance.bytes(32).toHex(),
            confederationId = roomId,
            proposerPublicKey = userPublicKey,
            userPublicKey = userPublicKey,
            eventJson = event.toJson(),
            approvedAt = Clock.System.now(),
            stage = ConfederationSigningStage.SELECTING,
        )
        database.confederationCeremonyDao().upsertAttempt(attempt)
        if (event.kind == MetadataEvent.KIND) {
            val carried = vouchersFor(database, held, event.id)
            announce(database, attempt, ChatMessage.TYPE_CONFEDERATION_SIGNING_PROPOSED, profileLine(database, carried))
            broadcast(database, sender, attempt, ConfederationSigningEvents.PROPOSAL, event.toJson(), carried.map { arrayOf(ConfederationSigningEvents.VOUCHER_TAG, it.toJson()) })
            publishAvailabilityByGroup(database, sender, attempt, held, carried.map { it.pubKey }.toSet())
            settleCrossing(database, sender, held, attempt, event.id)
        } else {
            announce(database, attempt, ChatMessage.TYPE_CONFEDERATION_SIGNING_PROPOSED, "A proposal for the confederation to sign: ${describe(event)}")
            broadcast(database, sender, attempt, ConfederationSigningEvents.PROPOSAL, event.toJson())
            publishAvailability(database, sender, attempt, held, available = true)
        }
        advance(database, sender, attempt.id)
        database.confederationCeremonyDao().getAttempt(attempt.id)!!
    }

    /** The line a profile's signing writes in the confederation's room: whose word it is signed on. */
    private suspend fun profileLine(database: GizaDatabase, vouchers: List<Event>): String =
        "Signing the profile endorsed by " + vouchers.map { ConfederationManager.nameOf(database, it.pubKey) }.joinToString()

    /**
     * Two attempts over one kind:0 -- two people in the order who both thought it their turn -- end in
     * the one whose id sorts first, on every device; the others are ended out loud (D6).
     */
    private suspend fun settleCrossing(database: GizaDatabase, sender: Sender, held: Held, attempt: ConfederationSigningAttempt, eventId: HexKey) {
        val running = database.confederationCeremonyDao().getAttempts(held.confederation.id, attempt.userPublicKey)
            .filter { it.isRunning && runCatching { Event.fromJson(it.eventJson).id }.getOrNull() == eventId }
        if (running.size < 2) return
        val keep = running.minBy { it.id }
        running.filter { it.id != keep.id }.forEach { failOut(database, sender, it, CROSSED) }
    }

    // ---- vouchers --------------------------------------------------------------------------------

    /**
     * Carries [voucher], which this device's group just signed, to the confederation's role holders for
     * [userPublicKey], who holds a seat in that group: what the other role holders act on (D5). The
     * voucher is the group's signed event, so it goes in an envelope as itself (docs/confederation-
     * room-removal.md, D7). Several of the group's role holders send the same one; receivers keep one.
     */
    suspend fun postVoucher(database: GizaDatabase, userPublicKey: HexKey, voucher: Event) {
        val parsed = ConfederationProfileStatements.parseVoucher(voucher) ?: return
        val held = held(database, parsed.confederation) ?: return
        if (held.plan.seatsOf(userPublicKey).none { it.group == voucher.pubKey }) return
        // Into the group's own room, where the group's role holders are (D2); its admins carry it on (D4).
        val room = database.chatRoomDao().findChatRoomById(voucher.pubKey)?.takeIf { it.chatRoom.mlsGroupState != null } ?: return
        carry(database, room, held.confederation.id, userPublicKey, listOf(voucher))
        ConfederationBridge.heardInRoom(database, room.chatRoom.id, held.confederation.id, listOf(voucher), userPublicKey)
    }

    // ---- inbound ---------------------------------------------------------------------------

    /**
     * A message heard in the confederation's room. Only an envelope of signed events is read (D3): a
     * bare rumor of a signing kind, or a voucher in the retired 30396 wrapper, is from a build that no
     * longer speaks for anyone, and is dropped.
     */
    suspend fun process(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        innerEvent: Event,
        userPublicKey: HexKey,
        nostrPrivateKey: ByteArray,
    ) {
        if (innerEvent.kind != ConfederationSigningEvents.CARRIED) {
            logger.w("Signing message kind ${innerEvent.kind} from ${innerEvent.pubKey.take(8)} is not a carried, signed one; dropping")
            return
        }
        val confederationId = ConfederationSigningEvents.parseConfederation(innerEvent.tags) ?: run {
            logger.w("Envelope ${innerEvent.id.take(8)} names no confederation; dropping")
            return
        }
        val carried = ConfederationSigningEvents.decodeCarried(innerEvent.content) ?: run {
            logger.w("Envelope ${innerEvent.id.take(8)} carries nothing readable; dropping")
            return
        }
        val verified = carried.filter { it.verify() }
        // What the group's admins owe the other groups' inboxes (D4).
        ConfederationBridge.heardInRoom(database, localChatRoom.chatRoom.id, confederationId, verified, userPublicKey)
        val sender = Sender(nostrPrivateKey)
        carried.forEach { receive(database, sender, confederationId, it, userPublicKey) }
    }

    /**
     * An envelope that came in through [inboxRoomId]'s inbox from another group's admin (D4): it has
     * crossed, so nobody of this group need carry it out, and where the group has seated members who
     * read no inbox it is owed into its room. With [nostrPrivateKey] it is acted on at once; without,
     * it is only filed, and acted on when its proposal, or the next message, arrives with a key.
     */
    suspend fun receiveFromInbox(database: GizaDatabase, inboxRoomId: String, rumor: Event, userPublicKey: HexKey, nostrPrivateKey: ByteArray?) {
        val confederationId = ConfederationSigningEvents.parseConfederation(rumor.tags) ?: return
        val carried = ConfederationSigningEvents.decodeCarried(rumor.content)?.filter { it.verify() } ?: return
        ConfederationBridge.heardInInbox(database, inboxRoomId, confederationId, carried, userPublicKey)
        if (nostrPrivateKey == null) {
            carried.forEach { hear(database, confederationId, it) }
            return
        }
        val sender = Sender(nostrPrivateKey)
        carried.forEach { receive(database, sender, confederationId, it, userPublicKey) }
    }

    /** Files [signed] as heard, and nothing more: for a path that holds no key to act with. */
    private suspend fun hear(database: GizaDatabase, confederationId: HexKey, signed: Event) {
        if (signed.kind !in ConfederationSigningEvents.SIGNED) return
        if (ConfederationSigningEvents.parseConfederation(signed.tags) != confederationId) return
        val attemptId = ConfederationSigningEvents.parseSessionId(signed.tags) ?: return
        val held = held(database, confederationId) ?: return
        if (held.plan.seatsOf(signed.pubKey).isEmpty()) return
        database.confederationCeremonyDao().insertHeard(
            ConfederationSigningHeard(signed.id, held.confederation.id, attemptId, signed.kind, signed.pubKey, signed.toJson())
        )
    }

    /** Queues [events] for [groupRoomId]'s room as one envelope from [userPublicKey]: a carrier's, carrying in (D4). */
    internal suspend fun queueEnvelope(database: GizaDatabase, groupRoomId: String, confederationId: HexKey, userPublicKey: HexKey, events: List<Event>): Boolean {
        val room = database.chatRoomDao().findChatRoomById(groupRoomId)?.takeIf { it.chatRoom.mlsGroupState != null } ?: return false
        carry(database, room, confederationId, userPublicKey, events)
        return true
    }

    /**
     * One signed event out of an envelope about [confederationId]: verified before anything else, then
     * filed as a voucher, or as a message of the attempt it names.
     */
    private suspend fun receive(database: GizaDatabase, sender: Sender, confederationId: HexKey, signed: Event, userPublicKey: HexKey) = mutex.withLock {
        if (!signed.verify()) {
            logger.w("A carried event ${signed.id.take(8)} does not verify as ${signed.pubKey.take(8)}'s; dropping")
            return@withLock
        }
        if (signed.kind == ConfederationKinds.VOUCHER) {
            // A group's own signed word, whoever carried it.
            val held = held(database, confederationId) ?: return@withLock
            if (signed.pubKey !in held.plan.groups) return@withLock
            if (ConfederationProfileStatements.parseVoucher(signed)?.confederation != held.confederation.id) return@withLock
            ConfederationProfileManager.recordVoucher(database, signed)
            return@withLock
        }
        if (signed.kind !in ConfederationSigningEvents.SIGNED) return@withLock
        if (ConfederationSigningEvents.parseConfederation(signed.tags) != confederationId) {
            logger.w("Signed message ${signed.id.take(8)} is about another confederation than its envelope; dropping")
            return@withLock
        }
        val attemptId = ConfederationSigningEvents.parseSessionId(signed.tags) ?: return@withLock
        val held = held(database, confederationId) ?: run {
            logger.i("Signing message for ${confederationId.take(12)}, which is no confederation here; dropping it")
            return@withLock
        }
        if (held.plan.seatsOf(signed.pubKey).isEmpty()) {
            logger.w("Signing message ${signed.id.take(8)} from ${signed.pubKey.take(8)}, who holds no seat; dropping")
            return@withLock
        }
        // Kept, whatever happens next: a round can arrive before its proposal, and the attempt is
        // rebuilt from what was heard (docs/confederation-room-removal.md, Phase 1).
        database.confederationCeremonyDao().insertHeard(
            ConfederationSigningHeard(
                id = signed.id,
                confederationId = held.confederation.id,
                sessionId = attemptId,
                kind = signed.kind,
                pubKey = signed.pubKey,
                eventJson = signed.toJson(),
            )
        )
        val attempt = if (signed.kind == ConfederationSigningEvents.PROPOSAL) {
            acceptProposal(database, sender, held, signed, attemptId, userPublicKey)
        } else {
            database.confederationCeremonyDao().getAttempt(attemptId)
        } ?: return@withLock
        if (!attempt.isRunning) return@withLock
        if (!record(database, held, attempt, signed)) return@withLock
        advance(database, sender, attempt.id)
    }

    private suspend fun acceptProposal(
        database: GizaDatabase,
        sender: Sender,
        held: Held,
        innerEvent: Event,
        attemptId: String,
        userPublicKey: HexKey,
    ): ConfederationSigningAttempt? {
        database.confederationCeremonyDao().getAttempt(attemptId)?.let { return it }
        if (held.plan.seatsOf(innerEvent.pubKey).isEmpty()) {
            logger.w("Signing proposal $attemptId from ${innerEvent.pubKey.take(8)}, who holds no role; dropping")
            return null
        }
        if (held.plan.seatsOf(userPublicKey).isEmpty()) return null
        val event = Event.fromJsonOrNull(innerEvent.content) ?: return null
        val attempt = ConfederationSigningAttempt(
            id = attemptId,
            confederationId = held.confederation.id,
            proposerPublicKey = innerEvent.pubKey,
            userPublicKey = userPublicKey,
            eventJson = event.toJson(),
        )
        ConfederationSigningEvents.parseVouchers(innerEvent.tags).forEach { ConfederationProfileManager.recordVoucher(database, it) }
        val refusal = refusalOf(database, held, event)
        if (refusal != null) {
            // Declined out loud, as a FROST member declines what it cannot check: this person's
            // roles will not sign, and the group can tell that from a phone in a pocket.
            logger.w("Signing proposal $attemptId refused: $refusal")
            database.confederationCeremonyDao().upsertAttempt(attempt.copy(declinedAt = Clock.System.now(), failureReason = refusal))
            publishAvailability(database, sender, attempt, held, available = false)
            return database.confederationCeremonyDao().getAttempt(attemptId)
        }
        database.confederationCeremonyDao().upsertAttempt(attempt)
        if (event.kind == MetadataEvent.KIND) {
            // Nobody is asked: each seat's group has already said, by its voucher or by not giving
            // one (docs/confederation-profile.md, D5).
            val vouchers = vouchersFor(database, held, event.id)
            announce(database, attempt, ChatMessage.TYPE_CONFEDERATION_SIGNING_PROPOSED, profileLine(database, vouchers))
            publishAvailabilityByGroup(database, sender, attempt, held, vouchers.map { it.pubKey }.toSet())
            replayStoredMessages(database, held, attempt)
            settleCrossing(database, sender, held, attempt, event.id)
            return database.confederationCeremonyDao().getAttempt(attemptId)
        }
        // This person answers it, as a person: their line asks them (D9).
        announce(database, attempt, ChatMessage.TYPE_CONFEDERATION_SIGNING_ASKED, "The confederation asks you to sign ${describe(event)}")
        replayStoredMessages(database, held, attempt)
        return database.confederationCeremonyDao().getAttempt(attemptId)
    }

    /**
     * This person's answer for each of their seats, from what their groups said: yes where the seat's
     * group vouched for the event, no where it did not. Says it as approved or declined, so nobody
     * is asked.
     */
    private suspend fun publishAvailabilityByGroup(database: GizaDatabase, sender: Sender, attempt: ConfederationSigningAttempt, held: Held, vouched: Set<HexKey>) {
        if (own(database, attempt, ConfederationSigningEvents.AVAILABILITY) != null) return
        val seats = held.plan.seatsOf(attempt.userPublicKey)
        val answers = seats.associate { it.group to if (it.group in vouched) ConfederationSigningEvents.YES else ConfederationSigningEvents.NO }
        val now = Clock.System.now()
        update(database, attempt) { if (answers.values.any { it == ConfederationSigningEvents.YES }) it.copy(approvedAt = now) else it.copy(declinedAt = now) }
        publishOwn(database, sender, attempt, ConfederationSigningEvents.AVAILABILITY, ConfederationRitualEvents.encodeByGroup(answers))
    }

    /**
     * Files one message. Per-person messages only from a person holding a role: an availability with
     * a value for exactly their roles, and a nonce, confirmation or partial with a value for some of
     * them -- only the roles the selection chose, which for somebody seated in several groups is
     * seldom all of theirs; [perRole] reads one per selected role and waits while any is missing. The
     * session only from the proposer; a failure from anyone with a role. Returns false when it ended
     * the attempt.
     */
    private suspend fun record(database: GizaDatabase, held: Held, attempt: ConfederationSigningAttempt, innerEvent: Event): Boolean {
        val sender = innerEvent.pubKey
        val groups = held.plan.seatsOf(sender).map { it.group }.toSet()
        when (innerEvent.kind) {
            in ConfederationSigningEvents.PER_PERSON -> {
                if (groups.isEmpty()) return true
                val keys = ConfederationRitualEvents.decodeByGroup(innerEvent.content)?.keys ?: return true
                val wellFormed = if (innerEvent.kind == ConfederationSigningEvents.AVAILABILITY) keys == groups else keys.isNotEmpty() && groups.containsAll(keys)
                if (!wellFormed) {
                    logger.w("Signing message kind ${innerEvent.kind} from ${sender.take(8)} does not fit the roles they hold; dropping")
                    return true
                }
                database.confederationCeremonyDao().insertSigningMessage(ConfederationSigningMessage(attempt.id, sender, innerEvent.kind, innerEvent.content))
            }
            ConfederationSigningEvents.SESSION -> {
                if (sender != attempt.proposerPublicKey) return true
                database.confederationCeremonyDao().insertSigningMessage(ConfederationSigningMessage(attempt.id, sender, innerEvent.kind, innerEvent.content))
            }
            ConfederationSigningEvents.FAILURE -> {
                if (groups.isEmpty()) return true
                fail(database, attempt, "Ended by ${ConfederationManager.nameOf(database, sender)}: ${innerEvent.content}")
                return false
            }
        }
        return true
    }

    // ---- the member's say --------------------------------------------------------------------

    fun isAwaitingApproval(attempt: ConfederationSigningAttempt): Boolean =
        attempt.isRunning && attempt.approvedAt == null && attempt.declinedAt == null

    suspend fun approve(database: GizaDatabase, attemptId: String, nostrPrivateKey: ByteArray) = mutex.withLock {
        val attempt = database.confederationCeremonyDao().getAttempt(attemptId)?.takeIf(::isAwaitingApproval) ?: return@withLock
        val sender = Sender(nostrPrivateKey)
        val held = held(database, attempt.confederationId) ?: return@withLock
        // Checked again: what is signed has to be what this device would sign now.
        refusalOf(database, held, Event.fromJson(attempt.eventJson))?.let { why ->
            update(database, attempt) { it.copy(declinedAt = Clock.System.now(), failureReason = why) }
            publishAvailability(database, sender, attempt, held, available = false)
            return@withLock
        }
        update(database, attempt) { it.copy(approvedAt = Clock.System.now()) }
        publishAvailability(database, sender, attempt, held, available = true)
        advance(database, sender, attemptId)
    }

    suspend fun decline(database: GizaDatabase, attemptId: String, nostrPrivateKey: ByteArray) = mutex.withLock {
        val attempt = database.confederationCeremonyDao().getAttempt(attemptId)?.takeIf(::isAwaitingApproval) ?: return@withLock
        val sender = Sender(nostrPrivateKey)
        val held = held(database, attempt.confederationId) ?: return@withLock
        update(database, attempt) { it.copy(declinedAt = Clock.System.now()) }
        publishAvailability(database, sender, attempt, held, available = false)
        advance(database, sender, attemptId)
    }

    /**
     * After a restart: an attempt this device sent nonces in and has not finished cannot finish
     * now, since the nonces went with the process. Ends each out loud. Others are moved on.
     */
    suspend fun resumeRunning(database: GizaDatabase, userPublicKey: HexKey, nostrPrivateKey: ByteArray): Int = mutex.withLock {
        val running = database.confederationCeremonyDao().getRunningAttempts(userPublicKey)
        running.forEach { attempt ->
            runCatching { advance(database, Sender(nostrPrivateKey), attempt.id) }
                .onFailure { logger.e("Could not resume signing attempt ${attempt.id}", it) }
        }
        running.size
    }

    // ---- the rounds ----------------------------------------------------------------------------

    private suspend fun advance(database: GizaDatabase, sender: Sender, attemptId: String) {
        val nostrPrivateKey = sender.nostrPrivateKey
        val attempt = database.confederationCeremonyDao().getAttempt(attemptId)?.takeIf { it.isRunning } ?: return
        val held = held(database, attempt.confederationId) ?: return
        val me = attempt.userPublicKey
        val plan = held.plan
        val event = Event.fromJson(attempt.eventJson)
        val message = ByteVector32(event.id)

        // 1. The proposer fixes the selection from the yeses, once there are enough.
        if (me == attempt.proposerPublicKey && own(database, attempt, ConfederationSigningEvents.SESSION) == null) {
            val availability = availability(database, attempt, plan)
            val selection = select(held, availability)
            if (selection == null) {
                if (!stillPossible(held, availability)) {
                    return failOut(database, sender, attempt, "Not enough admins of enough groups are willing to sign")
                }
                return moveTo(database, attempt, ConfederationSigningStage.SELECTING)
            }
            val session = ConfederationSigningSession.create(held.keyState, ByteVector32(attempt.id), selection, held.tweaks)
                .rightOrFail { return failOut(database, sender, attempt, "The signing session cannot be made: $it") }
            publishOwn(database, sender, attempt, ConfederationSigningEvents.SESSION,
                ConfederationSigningEvents.Session(selection.groups, session.dSign.toHex()).encode())
        }
        val sent = database.confederationCeremonyDao().getSigningMessage(attempt.id, attempt.proposerPublicKey, ConfederationSigningEvents.SESSION)
            ?.let { ConfederationSigningEvents.Session.decode(it.payload) }
            ?: return moveTo(database, attempt, ConfederationSigningStage.SELECTING)
        val selection = ConfederationSignerSelection(sent.selection)
        val session = ConfederationSigningSession.create(held.keyState, ByteVector32(attempt.id), selection, held.tweaks)
            .rightOrFail { return failOut(database, sender, attempt, "The proposer's selection is not one this confederation can sign with: $it") }
        if (!session.check(ByteVector(sent.dSign))) {
            return failOut(database, sender, attempt, "The proposer's signing session is not the one this device derives")
        }
        val selected = session.signers.mapNotNull { plan.seatOf(it) }
        val people = selected.map { it.admin }.distinct()
        val mine = selected.filter { it.admin == me }
        val host = { seat: ConfederationRosterBuilder.Seat -> ConfederationRosterBuilder.hostSecretKey(nostrPrivateKey, seat.group, plan.proposal.id) }

        // 2. Each selected role's nonce, made now and held in memory only.
        if (mine.isNotEmpty() && own(database, attempt, ConfederationSigningEvents.NONCES) == null) {
            val nonces = mine.associate { seat ->
                val share = shareOf(held, seat, host(seat)) ?: return failOut(database, sender, attempt, "This device's share no longer opens")
                val signer = ConfederationSigning.generateNonce(session, seat.roleId, share, ByteVector32(RandomInstance.bytes(32)))
                    .rightOrFail { return failOut(database, sender, attempt, "A nonce could not be made: $it") }
                signers[signerKey(me, attempt.id, seat.roleId)] = signer
                seat.group to signer.publicNonce.toHex()
            }
            publishOwn(database, sender, attempt, ConfederationSigningEvents.NONCES, ConfederationRitualEvents.encodeByGroup(nonces))
        }
        val nonces = perRole(database, attempt, selected, people, ConfederationSigningEvents.NONCES) { ByteVector(it) }
            ?: return moveTo(database, attempt, ConfederationSigningStage.NONCES)
        val transcript = ConfederationSigning.transcript(session, nonces)
            .rightOrFail { return failOut(database, sender, attempt, "The nonce transcript cannot be built: $it") }

        // 3. Each selected role confirms the transcript and the event.
        if (mine.isNotEmpty() && own(database, attempt, ConfederationSigningEvents.CONFIRMATIONS) == null) {
            val confirmations = mine.associate { seat ->
                val signer = signers[signerKey(me, attempt.id, seat.roleId)] ?: return failOut(database, sender, attempt, RESTARTED)
                seat.group to ConfederationSigning.confirm(signer, transcript, message, host(seat))
                    .rightOrFail { return failOut(database, sender, attempt, "Confirming failed: $it") }.toHex()
            }
            publishOwn(database, sender, attempt, ConfederationSigningEvents.CONFIRMATIONS, ConfederationRitualEvents.encodeByGroup(confirmations))
        }
        val confirmations = perRole(database, attempt, selected, people, ConfederationSigningEvents.CONFIRMATIONS) { ByteVector64(it) }
            ?: return moveTo(database, attempt, ConfederationSigningStage.CONFIRMING)
        val certificate = ConfederationSigning.certificate(session, transcript, message, confirmations)
            .rightOrFail { return failOut(database, sender, attempt, "The confirmations cannot be certified: $it") }
        if (!ConfederationSigning.verifyCertificate(session, transcript, message, certificate)) {
            return failOut(database, sender, attempt, "A confirmation does not verify")
        }

        // 4. Each selected role's partial: the signer is spent here, whatever happens.
        if (mine.isNotEmpty() && own(database, attempt, ConfederationSigningEvents.PARTIALS) == null) {
            val partials = mine.associate { seat ->
                val signer = signers.remove(signerKey(me, attempt.id, seat.roleId)) ?: return failOut(database, sender, attempt, RESTARTED)
                val share = shareOf(held, seat, host(seat)) ?: return failOut(database, sender, attempt, "This device's share no longer opens")
                seat.group to ConfederationSigning.sign(signer, share, transcript, message, certificate)
                    .rightOrFail { return failOut(database, sender, attempt, "Signing failed: $it") }.toHex()
            }
            publishOwn(database, sender, attempt, ConfederationSigningEvents.PARTIALS, ConfederationRitualEvents.encodeByGroup(partials))
        }
        val partials = perRole(database, attempt, selected, people, ConfederationSigningEvents.PARTIALS) { ByteVector32(it) }
            ?: return moveTo(database, attempt, ConfederationSigningStage.SIGNING)

        // 5. Every group's partial and the signature, on every device.
        complete(database, sender, attempt, held, session, transcript, certificate, message, event, partials)
    }

    private suspend fun complete(
        database: GizaDatabase,
        sender: Sender,
        attempt: ConfederationSigningAttempt,
        held: Held,
        session: ConfederationSigningSession,
        transcript: fr.acinq.bitcoin.crypto.confederation.ConfederationNonceTranscript,
        certificate: ConfederationConfirmationCertificate,
        message: ByteVector32,
        event: Event,
        partials: Map<ConfederationRoleId, ByteVector32>,
    ) {
        val groupPartials = session.groups.associateWith { groupId ->
            ConfederationSigning.aggregateGroup(session, transcript, message, certificate, groupId, partials.filterKeys { it.groupId == groupId })
                .rightOrFail { culprit -> return failOut(database, sender, attempt, "Group ${held.plan.groups.getOrNull(groupId.toInt())?.let { ConfederationManager.nameOf(database, it) }}'s partial does not add up: $culprit") }
        }
        val signature = ConfederationSigning.aggregate(session, transcript, message, certificate, groupPartials)
            .rightOrFail { return failOut(database, sender, attempt, "The signature cannot be assembled: $it") }
        if (!Crypto.verifySignatureSchnorr(message, signature, held.key)) {
            return failOut(database, sender, attempt, "The signature does not verify as the confederation's")
        }
        val signed = Event(event.id, event.pubKey, event.createdAt, event.kind, event.tags, event.content, signature.toHex())
        update(database, attempt) { it.copy(stage = ConfederationSigningStage.COMPLETE, signedEventJson = signed.toJson()) }
        announce(
            database, attempt,
            when (signed.kind) {
                MetadataEvent.KIND -> ChatMessage.TYPE_GROUP_PROFILE_SIGNED
                ConfederationCharterEvent.KIND -> ChatMessage.TYPE_CONFEDERATION_FORMED
                else -> ChatMessage.TYPE_GROUP_POST_SIGNED
            },
            "The confederation signed ${describe(signed)}",
        )
        // The charter is the confederation's public statement: filed as Part A's events are, and
        // owed to relays by the device that proposed it (D9), where the member groups' devices hear it.
        if (signed.kind == ConfederationCharterEvent.KIND) {
            ConfederationManager.record(database, signed)
            if (attempt.proposerPublicKey == attempt.userPublicKey) database.confederationDao().markOwn(signed.id, attempt.id)
        }
        // A post: filed under the confederation, where its screen reads it and nothing depends on a
        // room (docs/confederation-room-removal.md, D8).
        if (signed.kind == TextNoteEvent.KIND) {
            database.confederationDao().record(
                ConfederationEvent(
                    id = signed.id,
                    kind = signed.kind,
                    pubKey = signed.pubKey,
                    proposalId = signed.id,
                    eventCreatedAt = signed.createdAt,
                    eventJson = signed.toJson(),
                    confederationId = signed.pubKey,
                )
            )
            // Published, by every device that signed it: with no room there is no screen to send it
            // from, and the same event from several devices is one to a relay
            // (docs/confederation-room-removal.md, D10).
            database.confederationDao().markOwn(signed.id, attempt.id)
        }
        // A profile its groups decided: filed under the confederation beside the change it came from,
        // and owed to relays by the device that started the signing (docs/confederation-profile.md, D7).
        if (signed.kind == MetadataEvent.KIND) {
            val changeId = vouchersFor(database, held, signed.id, now = 0).firstNotNullOfOrNull { ConfederationProfileStatements.parseVoucher(it)?.changeId }
            ConfederationProfileManager.recordProfile(database, signed, changeId)
            // Owed by every device that signed it, not only the one that started it: the same event
            // from several devices is one event to a relay, and nobody waits on one phone (D7, as built).
            database.confederationDao().markOwn(signed.id, attempt.id)
        }
        logger.i("Confederation ${held.confederation.id.take(12)} signed ${signed.id.take(8)}")
    }

    // ---- helpers ---------------------------------------------------------------------------

    /** The roles available to sign, by role: true for a yes, false for a no. Missing for a person who has not said. */
    private suspend fun availability(database: GizaDatabase, attempt: ConfederationSigningAttempt, plan: Plan): Map<ConfederationRoleId, Boolean> =
        plan.people.flatMap { person ->
            val said = database.confederationCeremonyDao().getSigningMessage(attempt.id, person, ConfederationSigningEvents.AVAILABILITY)
                ?.let { ConfederationRitualEvents.decodeByGroup(it.payload) } ?: return@flatMap emptyList()
            plan.seatsOf(person).mapNotNull { seat -> said[seat.group]?.let { seat.roleId to (it == ConfederationSigningEvents.YES) } }
        }.toMap()

    /**
     * The first `T` groups, in roster order, with at least `t_g` yeses, and in each the `t_g` lowest
     * admins who said yes. Null while that many are not yet in.
     */
    private fun select(held: Held, availability: Map<ConfederationRoleId, Boolean>): ConfederationSignerSelection? {
        val groups = held.roster.groups.mapNotNull { group ->
            val yes = group.roles.map { it.id }.filter { availability[it] == true }.map { it.adminId }.sorted()
            if (yes.size >= group.threshold) group.groupId to yes.take(group.threshold).toSet() else null
        }
        if (groups.size < held.roster.outerThreshold) return null
        return ConfederationSignerSelection(groups.take(held.roster.outerThreshold).toMap())
    }

    /** Whether enough roles that have not said no remain for a selection to be possible. */
    private fun stillPossible(held: Held, availability: Map<ConfederationRoleId, Boolean>): Boolean =
        held.roster.groups.count { group -> group.roles.count { availability[it.id] != false } >= group.threshold } >= held.roster.outerThreshold

    private suspend fun <T> perRole(
        database: GizaDatabase,
        attempt: ConfederationSigningAttempt,
        selected: List<ConfederationRosterBuilder.Seat>,
        people: List<HexKey>,
        kind: Kind,
        read: (String) -> T,
    ): Map<ConfederationRoleId, T>? {
        val byPerson = people.associateWith { person ->
            val message = database.confederationCeremonyDao().getSigningMessage(attempt.id, person, kind) ?: return null
            ConfederationRitualEvents.decodeByGroup(message.payload) ?: return null
        }
        return selected.associate { seat -> seat.roleId to read(byPerson.getValue(seat.admin)[seat.group] ?: return null) }
    }

    /** This device's share for [seat], opened from the recovery package it kept. */
    private fun shareOf(held: Held, seat: ConfederationRosterBuilder.Seat, host: fr.acinq.bitcoin.PrivateKey): ConfederationShare? {
        val hex = ConfederationRitualEvents.decodeByGroup(held.confederation.recoveryPackages)?.get(seat.group) ?: return null
        val recovery = (ConfederationRecoveryPackage.fromData(ByteVector(hex), host) as? Either.Right)?.value ?: return null
        return (recovery.open(host, held.keyState) as? Either.Right)?.value
    }

    private suspend fun publishAvailability(database: GizaDatabase, sender: Sender, attempt: ConfederationSigningAttempt, held: Held, available: Boolean) {
        if (own(database, attempt, ConfederationSigningEvents.AVAILABILITY) != null) return
        val value = if (available) ConfederationSigningEvents.YES else ConfederationSigningEvents.NO
        publishOwn(
            database, sender, attempt, ConfederationSigningEvents.AVAILABILITY,
            ConfederationRitualEvents.encodeByGroup(held.plan.seatsOf(attempt.userPublicKey).associate { it.group to value }),
        )
    }

    private suspend fun own(database: GizaDatabase, attempt: ConfederationSigningAttempt, kind: Kind) =
        database.confederationCeremonyDao().getSigningMessage(attempt.id, attempt.userPublicKey, kind)

    private suspend fun publishOwn(database: GizaDatabase, sender: Sender, attempt: ConfederationSigningAttempt, kind: Kind, content: String) {
        broadcast(database, sender, attempt, kind, content)
        database.confederationCeremonyDao().insertSigningMessage(ConfederationSigningMessage(attempt.id, attempt.userPublicKey, kind, content))
    }

    /**
     * Signs one message as this device's owner and sends it, carried (D3): tagged with its attempt and
     * its confederation, so it means the same wherever it is carried to.
     */
    private suspend fun broadcast(
        database: GizaDatabase,
        sender: Sender,
        attempt: ConfederationSigningAttempt,
        kind: Kind,
        content: String,
        extraTags: List<Array<String>> = emptyList(),
    ) {
        val tags = (listOf(ConfederationSigningEvents.sessionTag(attempt.id), ConfederationSigningEvents.confederationTag(attempt.confederationId)) + extraTags).toTypedArray()
        val signed = NostrSignerSync(KeyPair(sender.nostrPrivateKey)).sign<Event>(Clock.System.now().epochSeconds, kind, tags, content)
        check(signed.pubKey == attempt.userPublicKey) { "A signing message has to be signed by the person whose attempt it is" }
        val held = held(database, attempt.confederationId) ?: return
        val rooms = roomsFor(database, held, attempt.userPublicKey)
        if (rooms.isEmpty()) logger.w("Signing message kind $kind for ${attempt.id.take(8)}: this device holds none of its owner's groups' rooms, so it goes nowhere")
        rooms.forEach { room ->
            carry(database, room, attempt.confederationId, attempt.userPublicKey, listOf(signed))
            // This device's owner may be one of the group's admins, who carry it on (D4).
            ConfederationBridge.heardInRoom(database, room.chatRoom.id, attempt.confederationId, listOf(signed), attempt.userPublicKey)
        }
    }

    /** Queues an envelope of [events] for [room], encrypted to the room as a group event: a seat group's room, or the confederation's. */
    private suspend fun carry(database: GizaDatabase, room: LocalChatRoom, confederationId: HexKey, userPublicKey: HexKey, events: List<Event>) {
        // Names the room, so the same events written into two rooms -- by someone seated in two
        // groups -- are two envelopes rather than one row overwriting the other.
        val tags = arrayOf(ConfederationSigningEvents.confederationTag(confederationId), arrayOf(ConfederationSigningEvents.ROOM_TAG, room.chatRoom.id))
        val content = ConfederationSigningEvents.encodeCarried(events)
        val createdAt = Clock.System.now().epochSeconds
        val id = EventHasher.hashId(userPublicKey, createdAt, ConfederationSigningEvents.CARRIED, tags, content)
        database.marmotInnerEventDao().upsert(
            MarmotInnerEvent(
                id = id,
                publicKey = userPublicKey,
                kind = ConfederationSigningEvents.CARRIED,
                createdAt = Instant.fromEpochSeconds(createdAt),
                tags = tags,
                content = content,
                chatRoomId = room.chatRoom.id,
            )
        )
    }

    /** Feeds in what was heard for [attempt] before its proposal arrived, by whichever path it came. */
    private suspend fun replayStoredMessages(database: GizaDatabase, held: Held, attempt: ConfederationSigningAttempt) {
        database.confederationCeremonyDao().getHeardForSession(attempt.id)
            .filter { it.kind != ConfederationSigningEvents.PROPOSAL }
            .forEach { heard ->
                val event = Event.fromJsonOrNull(heard.eventJson) ?: return@forEach
                if (!record(database, held, database.confederationCeremonyDao().getAttempt(attempt.id) ?: return, event)) return
            }
    }

    private inline fun <T> Either<Throwable, T>.rightOrFail(onLeft: (String) -> Nothing): T = when (this) {
        is Either.Right -> value
        is Either.Left -> onLeft(value.message ?: value.toString())
    }

    private suspend fun update(
        database: GizaDatabase,
        attempt: ConfederationSigningAttempt,
        transform: (ConfederationSigningAttempt) -> ConfederationSigningAttempt,
    ): ConfederationSigningAttempt {
        val current = database.confederationCeremonyDao().getAttempt(attempt.id) ?: attempt
        val next = transform(current).copy(updatedAt = Clock.System.now())
        database.confederationCeremonyDao().upsertAttempt(next)
        return next
    }

    private suspend fun moveTo(database: GizaDatabase, attempt: ConfederationSigningAttempt, stage: ConfederationSigningStage) {
        if (attempt.stage != stage) update(database, attempt) { it.copy(stage = stage) }
    }

    private suspend fun failOut(database: GizaDatabase, sender: Sender, attempt: ConfederationSigningAttempt, reason: String) {
        broadcast(database, sender, attempt, ConfederationSigningEvents.FAILURE, reason)
        fail(database, attempt, reason)
    }

    private suspend fun fail(database: GizaDatabase, attempt: ConfederationSigningAttempt, reason: String) {
        val current = database.confederationCeremonyDao().getAttempt(attempt.id) ?: attempt
        if (!current.isRunning) return
        // Whatever this device was holding for the attempt goes with it.
        signers.keys.filter { it.startsWith("${current.userPublicKey}/${current.id}/") }.forEach { signers.remove(it)?.abort() }
        update(database, current) { it.copy(stage = ConfederationSigningStage.FAILED, failureReason = reason) }
        logger.w("Signing attempt ${attempt.id} failed: $reason")
        announce(database, current, ChatMessage.TYPE_CONFEDERATION_SIGNING_FAILED, "The confederation did not sign: $reason")
    }

    private fun describe(event: Event): String = when (event.kind) {
        MetadataEvent.KIND -> "its profile"
        TextNoteEvent.KIND -> "a post"
        ConfederationCharterEvent.KIND -> "its charter"
        else -> "an event of kind ${event.kind}"
    }

    /**
     * A line about [attempt] in the room of every group its person holds a seat in that this device
     * holds, written by this device for itself and sent nowhere (docs/confederation-room-removal.md,
     * D9): where a role holder looks, now that the confederation has no room.
     */
    private suspend fun announce(database: GizaDatabase, attempt: ConfederationSigningAttempt, type: String, content: String) {
        val held = held(database, attempt.confederationId) ?: return
        roomsFor(database, held, attempt.userPublicKey).forEach { room ->
            database.chatMessageDao().upsert(
                ChatMessage(
                    // The attempt, so the line opens it. Not a FROST session: the column has no key
                    // onto one, and the transcript reads it by the line's type.
                    frostSigningSessionId = attempt.id,
                    // An ask is to this device's owner, so it is theirs, as a FROST ask is (NotificationClassifier.NEEDS_YOU).
                    senderPublicKey = if (type == ChatMessage.TYPE_CONFEDERATION_SIGNING_ASKED) attempt.userPublicKey else attempt.proposerPublicKey,
                    isUserMessage = type == ChatMessage.TYPE_CONFEDERATION_SIGNING_ASKED,
                    giftWrapPayloadId = null,
                    marmotGroupEventId = null,
                    marmotInnerEventId = null,
                    chatRoomId = room.chatRoom.id,
                    content = content,
                    messageType = type,
                )
            )
        }
    }

    /** For tests: forget every live signer, as a restart would. */
    internal fun forgetSignersForTest() {
        signers.values.forEach { it.abort() }
        signers.clear()
    }
}
