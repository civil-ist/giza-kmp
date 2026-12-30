package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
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
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Instant
import androidx.room3.immediateTransaction
import androidx.room3.useWriterConnection
import androidx.room3.withWriteTransaction
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mobi.giza.compose.nostr.MessageTime
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.Confederation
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
import mobi.giza.compose.nostr.confederation.ConfederationChangeState
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.confederation.ConfederationChangeStatements
import mobi.giza.compose.nostr.confederation.ConfederationRitualEvents
import mobi.giza.compose.nostr.confederation.ConfederationRosterBuilder
import mobi.giza.compose.nostr.confederation.ConfederationRosterBuilder.Plan
import mobi.giza.compose.nostr.confederation.ConfederationSigningEvents
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent

/**
 * A confederation signing an event as itself, one person per device (docs/confederation.md,
 * Phase 14), over upstream's Option A signing, in the confederation's own Marmot room.
 *
 * Nobody is asked. What the confederation signs its groups have already decided, each by its own
 * quorum, and each group that endorsed it signed a voucher (docs/confederation-profile.md, D5;
 * docs/confederation-proposals.md): a role holder's device says yes for each of their seats whose
 * group vouched and no for the rest. An event without vouchers from `T` groups is refused, whatever
 * its kind. The proposer, who coordinates, fixes the selection from the first yeses -- at least `T` groups,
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
 * WARNING: upstream's confederation module is experimental and unaudited.
 */
object ConfederationSigningManager {
    private val logger = Logger.withTag("ConfederationSigningManager")

    /** Never taken directly: only through [locked], which takes the database's writer first. */
    private val mutex = Mutex()

    /**
     * [block] under [mutex], taken after the database's one writer connection and never before it.
     *
     * A signing round reaches a group's admin twice: in the group's room, where `NostrDao` files it
     * from inside `storeNostrEvent`'s transaction, which already holds the writer, and through the
     * group's inbox, which holds nothing. Both end in [receive]. Taking the mutex first on the inbox
     * path while the room path held the writer and waited for the mutex deadlocked the two, and
     * every write in the app queued behind them: chats and group details stopped loading on every
     * device in the signing. One order, the writer then the mutex, everywhere. On the room path the
     * writer is the transaction's own, re-entered; elsewhere this waits for it, and each statement
     * inside commits as it did before, since holding the connection opens no transaction.
     */
    private suspend fun <T> locked(
        database: GizaDatabase,
        holdWriter: Boolean = true,
        block: suspend () -> T,
    ): T = if (holdWriter) {
        database.useWriterConnection { mutex.withLock { lockedForTest?.invoke(); block() } }
    } else {
        // Remote signers (NIP-46) never enter receive() from inside NostrDao's @Transaction
        // (they record in the room via recordFromRoomOnly and drain afterward via drainHeard),
        // so holding Room's single writer connection across user-approved signing round-trips
        // is unnecessary and would starve concurrent DB writers while waiting for approval.
        mutex.withLock { lockedForTest?.invoke(); block() }
    }

    /** Run by [locked] with the lock held, before its block: where a test holds one path while another moves. */
    internal var lockedForTest: (suspend () -> Unit)? = null

    /** Run in [complete] just before opening the atomic completion transaction, for race tests. */
    internal var beforeCompleteCommitForTest: (suspend (ConfederationSigningAttempt) -> Unit)? = null

    /** Wall clock used for expiry checks; overridable in tests. */
    internal var clock: () -> Instant = { Clock.System.now() }

    private fun nowEpochSeconds(): Long = clock().epochSeconds

    /** Live signer states, by user, attempt and role. In memory only, by design. */
    private val signers = mutableMapOf<String, ConfederationSigner>()

    private fun signerKey(user: HexKey, confederationId: HexKey, attemptId: String, role: ConfederationRoleId) =
        "$user/$confederationId/$attemptId/${role.groupId}:${role.adminId}"

    internal fun newAttemptId(confederationId: HexKey, entropy: ByteArray = RandomInstance.bytes(32)): HexKey {
        require(entropy.size == 32)
        return Crypto.sha256(confederationId.hexToByteArray() + entropy).toHex()
    }

    /** The kinds a confederation signs here: its profile, its posts and its charter (Phase 15). */
    val SIGNABLE_KINDS: Set<Kind> = ConfederationKinds.SIGNABLE

    const val RESTARTED = "A device restarted while signing, so this attempt cannot finish. It will be started again"

    /**
     * Anything asked for without enough of its groups' vouchers (docs/confederation-profile.md, D5;
     * docs/confederation-proposals.md).
     */
    const val THROUGH_GROUPS = "A confederation signs only what its groups propose, and not enough of them have endorsed this"

    /** A kind:0 older than one the confederation has already signed: relays would keep the newer. */
    const val SUPERSEDED = "The confederation has signed a newer profile since"

    /** A charter when the confederation has signed one already. */
    const val CHARTERED = "The confederation has signed its charter already"

    /** Two attempts over the same event: the one whose id sorts first goes on (D6). */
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

    /** The host-key seed and async signer this device uses for a signing attempt. */
    private class Sender(val actor: ConfederationActor) {
        val hostKeySeed: ByteArray get() = actor.hostKeySeed
        val signer get() = actor.signer
    }

    /**
     * Where [userPublicKey]'s messages about a confederation go (docs/confederation-room-removal.md,
     * D2): the room of every group they hold a seat in that this device holds. Each group's admins
     * carry them on to the other groups (D4).
     */
    private suspend fun ownSeats(database: GizaDatabase, plan: Plan, userPublicKey: HexKey): List<ConfederationRosterBuilder.Seat> =
        plan.seatsOf(userPublicKey).filter { seat ->
            val room = database.chatRoomDao().findChatRoomById(seat.group)?.chatRoom
            room?.mlsGroupState != null && room.leftGroupAt == null && RoomMembers.of(database, seat.group)?.contains(userPublicKey) != false
        }

    private suspend fun isKnownNonmember(database: GizaDatabase, seat: ConfederationRosterBuilder.Seat): Boolean =
        RoomMembers.of(database, seat.group)?.contains(seat.admin) == false

    private suspend fun roomsFor(database: GizaDatabase, held: Held, userPublicKey: HexKey): List<LocalChatRoom> =
        ownSeats(database, held.plan, userPublicKey).map { it.group }.distinct()
            .mapNotNull { group -> database.chatRoomDao().findChatRoomById(group)?.takeIf { it.chatRoom.mlsGroupState != null && it.chatRoom.leftGroupAt == null } }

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
        held(database, confederationId)?.let { ownSeats(database, it.plan, userPublicKey).isNotEmpty() } == true

    /** Why this device would not sign [event] for [held]'s confederation under [changeId], or null. */
    private suspend fun refusalOf(
        database: GizaDatabase,
        held: Held,
        event: Event,
        changeId: HexKey?,
        now: Long = nowEpochSeconds(),
    ): String? =
        basicRefusalOf(held, event) ?: groupsRefusalOf(database, held, event, changeId, now)

    /**
     * Everything is signed only on its groups' word: an exact change that is currently
     * [ConfederationChangeState.ENDORSED] (neither withdrawn nor expired), backed by signed
     * vouchers from at least `T` member groups matching that exact `changeId`, `eventId`, and
     * `expiresAt` (docs/confederation-profile.md, D5). And nothing that would change nothing:
     * no profile older than one signed since, no second charter.
     */
    private suspend fun groupsRefusalOf(
        database: GizaDatabase,
        held: Held,
        event: Event,
        changeId: HexKey?,
        now: Long = nowEpochSeconds(),
    ): String? {
        if (changeId == null) return THROUGH_GROUPS
        val status = ConfederationProfileManager.status(database, changeId, now) ?: return THROUGH_GROUPS
        val change = status.change
        if (change.confederation != held.confederation.id ||
            change.eventId != event.id ||
            change.threshold != held.plan.proposal.threshold ||
            change.groups.toSet() != held.plan.groups.toSet()
        ) {
            return THROUGH_GROUPS
        }
        when (status.state) {
            ConfederationChangeState.ENDORSED -> Unit
            ConfederationChangeState.WITHDRAWN -> return "The proposing group withdrew this change"
            ConfederationChangeState.EXPIRED -> return "This change has expired"
            ConfederationChangeState.SUPERSEDED -> return if (event.kind == ConfederationCharterEvent.KIND) CHARTERED else SUPERSEDED
            else -> return THROUGH_GROUPS
        }
        if (vouchersFor(database, held, change, now).size < held.plan.proposal.threshold) return THROUGH_GROUPS
        val signed = ConfederationProfileManager.signed(database, held.confederation.id)
        if (event.kind == MetadataEvent.KIND) {
            val newest = signed.profiles.newest
            if (newest != null && newest.second != event.id && (newest.first > event.createdAt || (newest.first == event.createdAt && newest.second < event.id))) return SUPERSEDED
        }
        if (event.kind == ConfederationCharterEvent.KIND && signed.charter != null && signed.charter.second != event.id) return CHARTERED
        return null
    }

    /** The vouchers for exactly [change] this device holds, one per member group, matching expiry and unexpired. */
    internal suspend fun vouchersFor(
        database: GizaDatabase,
        held: Held,
        change: ConfederationChangeStatements.Change,
        now: Long = nowEpochSeconds(),
    ): List<Event> {
        if (change.isExpiredAt(now)) return emptyList()
        return database.confederationDao().getEventsForProposal(change.id)
            .filter { it.kind == ConfederationKinds.VOUCHER }
            .map { it.toEvent() }
            .filter { voucher ->
                val parsed = ConfederationChangeStatements.parseVoucher(voucher)
                parsed != null &&
                    parsed.vouchesFor(change) &&
                    voucher.pubKey in held.plan.groups &&
                    GroupKeyStateEvent.isSignedByRoom(voucher, voucher.pubKey)
            }
            .distinctBy { it.pubKey }
    }

    private fun resolveChangeIdForProposal(
        vouchers: List<Event>,
        explicitChangeId: HexKey? = null,
    ): HexKey? {
        val parsedIds = mutableSetOf<HexKey>()
        for (voucher in vouchers) {
            val parsed = ConfederationChangeStatements.parseVoucher(voucher) ?: return null
            parsedIds += parsed.changeId
        }
        if (explicitChangeId != null) {
            if (parsedIds.any { it != explicitChangeId }) return null
            return explicitChangeId
        }
        return parsedIds.singleOrNull()
    }

    /**
     * The exact `changeId` this [attempt] was accepted under, or `null` if [attempt] was refused
     * at ingress (never entered signing). Reads the durable `PROPOSAL` signing-message row first
     * so `sweepHeard()` deleting `ConfederationSigningHeard` for `FAILED` attempts preserves
     * exponential backoff for genuine operational failures.
     */
    internal suspend fun acceptedChangeId(database: GizaDatabase, attempt: ConfederationSigningAttempt): HexKey? {
        val durable = database.confederationCeremonyDao()
            .getSigningMessage(attempt.id, attempt.proposerPublicKey, ConfederationSigningEvents.PROPOSAL)
            ?.payload
            ?.takeIf(ConfederationKinds::isHex32)
        if (durable != null) return durable
        // Pre-upgrade fallback: exclude ingress-refused rows that never accepted the proposal.
        if (attempt.stage == ConfederationSigningStage.FAILED && attempt.approvedAt == null && attempt.declinedAt != null) {
            return null
        }
        return resolveAttemptChangeId(database, attempt)
    }

    private suspend fun resolveAttemptChangeId(database: GizaDatabase, attempt: ConfederationSigningAttempt): HexKey? {
        val durable = database.confederationCeremonyDao()
            .getSigningMessage(attempt.id, attempt.proposerPublicKey, ConfederationSigningEvents.PROPOSAL)
            ?.payload
            ?.takeIf(ConfederationKinds::isHex32)
        if (durable != null) return durable
        val proposal = database.confederationCeremonyDao().getHeardForSession(attempt.confederationId, attempt.id)
            .firstOrNull { it.kind == ConfederationSigningEvents.PROPOSAL }
            ?.let { Event.fromJsonOrNull(it.eventJson) }
            ?: return null
        return resolveChangeIdForProposal(
            vouchers = ConfederationSigningEvents.parseVouchers(proposal.tags),
            explicitChangeId = ConfederationSigningEvents.parseChangeId(proposal.tags),
        )
    }

    /**
     * Whether [refusalOf] failed only because the 9435 change statement (or its 9436 endorsements)
     * has not yet reached this device, while the proposal itself already carries threshold valid,
     * unexpired, member-group-signed vouchers for this exact `(resolvedChangeId, event.id)`.
     *
     * Deferring ONLY when threshold valid room-signed vouchers are carried ensures:
     * - Out-of-order valid proposals wait quietly in `ConfederationSigningHeard` and open once the
     *   9435/9436 statements arrive (via [reopenDeferredProposals] or [drainHeard]).
     * - A single malicious role holder cannot forge threshold member-group Schnorr signatures, so
     *   invalid/replayed/withdrawn/expired proposals are refused immediately and marked `FAILED`.
     */
    private suspend fun isTransientOutOfOrderRefusal(
        database: GizaDatabase,
        held: Held,
        event: Event,
        resolvedChangeId: HexKey?,
        carriedVouchers: List<Event>,
        now: Long,
    ): Boolean {
        if (resolvedChangeId == null) return false
        if (basicRefusalOf(held, event) != null) return false
        val status = ConfederationProfileManager.status(database, resolvedChangeId, now)
        val waitingForChangeOrEndorsement = when {
            status == null -> true
            status.state == ConfederationChangeState.OPEN -> {
                val change = status.change
                change.confederation == held.confederation.id &&
                    change.eventId == event.id &&
                    change.threshold == held.plan.proposal.threshold &&
                    change.groups.toSet() == held.plan.groups.toSet() &&
                    !change.isExpiredAt(now)
            }
            else -> false
        }
        if (!waitingForChangeOrEndorsement) return false
        val validVouchingGroups = carriedVouchers.mapNotNull { voucher ->
            val parsed = ConfederationChangeStatements.parseVoucher(voucher) ?: return@mapNotNull null
            if (parsed.changeId == resolvedChangeId &&
                parsed.eventId == event.id &&
                parsed.confederation == held.confederation.id &&
                parsed.expiresAt > now &&
                voucher.pubKey in held.plan.groups &&
                GroupKeyStateEvent.isSignedByRoom(voucher, voucher.pubKey)
            ) {
                voucher.pubKey
            } else {
                null
            }
        }.toSet()
        return validVouchingGroups.size >= held.plan.proposal.threshold
    }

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

    // ---- proposing -------------------------------------------------------------------------

    /**
     * Starts [confederationId]'s signing of one event its groups have endorsed: [vouchers] from at
     * least `T` of them, carried on the proposal. Who starts it is `ConfederationChangeFollowThrough`'s
     * to say (D6); nobody is asked.
     */
    suspend fun propose(
        database: GizaDatabase,
        confederationId: HexKey,
        userPublicKey: HexKey,
        kind: Kind,
        tags: Array<Array<String>>,
        content: String,
        nostrPrivateKey: ByteArray,
        createdAt: Long = Clock.System.now().epochSeconds,
        /** The groups' vouchers it is signed on, carried on the proposal (D5). */
        vouchers: List<Event>,
        changeId: HexKey? = null,
    ): ConfederationSigningAttempt = propose(
        database = database,
        confederationId = confederationId,
        userPublicKey = userPublicKey,
        kind = kind,
        tags = tags,
        content = content,
        actor = ConfederationActor.local(nostrPrivateKey),
        createdAt = createdAt,
        vouchers = vouchers,
        changeId = changeId,
    )

    /** Suspending [ConfederationActor] variant of [propose] supporting both local keys and NIP-46 remote signers. */
    suspend fun propose(
        database: GizaDatabase,
        confederationId: HexKey,
        userPublicKey: HexKey,
        kind: Kind,
        tags: Array<Array<String>>,
        content: String,
        actor: ConfederationActor,
        createdAt: Long = Clock.System.now().epochSeconds,
        vouchers: List<Event>,
        changeId: HexKey? = null,
    ): ConfederationSigningAttempt = locked(database, holdWriter = actor.isLocalSigner) {
        val roomId = confederationId
        val held = held(database, roomId) ?: throw IllegalStateException("This device holds no record of this confederation")
        val sender = Sender(actor)
        check(ownSeats(database, held.plan, userPublicKey).isNotEmpty()) { "Only someone who still holds a role in the confederation can propose for it" }
        check(roomsFor(database, held, userPublicKey).isNotEmpty()) { "This device holds none of your groups' rooms, so nobody would hear the proposal" }
        val id = EventHasher.hashId(roomId, createdAt, kind, tags, content)
        val event = Event(id, roomId, createdAt, kind, tags, content, "")
        val resolvedChangeId = resolveChangeIdForProposal(vouchers, changeId)
        if (resolvedChangeId != null) {
            vouchers.forEach { voucher ->
                val parsed = ConfederationChangeStatements.parseVoucher(voucher)
                if (parsed != null &&
                    parsed.changeId == resolvedChangeId &&
                    parsed.eventId == event.id &&
                    parsed.confederation == held.confederation.id &&
                    voucher.pubKey in held.plan.groups
                ) {
                    ConfederationProfileManager.recordVoucher(database, voucher)
                }
            }
        }
        val now = nowEpochSeconds()
        refusalOf(database, held, event, resolvedChangeId, now)?.let { throw IllegalArgumentException(it) }
        val change = ConfederationProfileManager.change(database, resolvedChangeId!!)
            ?: throw IllegalArgumentException(THROUGH_GROUPS)

        var attemptId = newAttemptId(roomId)
        while (database.confederationCeremonyDao().getAttempt(attemptId) != null) attemptId = newAttemptId(roomId)
        val attempt = ConfederationSigningAttempt(
            id = attemptId,
            confederationId = roomId,
            proposerPublicKey = userPublicKey,
            userPublicKey = userPublicKey,
            eventJson = event.toJson(),
            approvedAt = clock(),
            stage = ConfederationSigningStage.SELECTING,
        )
        val carried = vouchersFor(database, held, change, now)
        val proposalContent = event.toJson()
        val proposal = sign(
            sender, attempt, ConfederationSigningEvents.PROPOSAL, proposalContent,
            listOf(ConfederationSigningEvents.changeTag(resolvedChangeId)) +
                carried.map { arrayOf(ConfederationSigningEvents.VOUCHER_TAG, it.toJson()) },
        )
        database.withWriteTransaction {
            database.confederationCeremonyDao().upsertAttempt(attempt)
            announce(database, attempt, ChatMessage.TYPE_CONFEDERATION_SIGNING_PROPOSED, endorsedLine(database, event, carried), clock())
            queue(database, attempt, proposal)
            database.confederationCeremonyDao().insertHeard(
                ConfederationSigningHeard(
                    id = proposal.id,
                    confederationId = held.confederation.id,
                    sessionId = attempt.id,
                    kind = proposal.kind,
                    pubKey = proposal.pubKey,
                    eventJson = proposal.toJson(),
                )
            )
            database.confederationCeremonyDao().insertSigningMessage(
                ConfederationSigningMessage(attempt.id, attempt.userPublicKey, ConfederationSigningEvents.PROPOSAL, resolvedChangeId)
            )
        }
        publishAvailabilityByGroup(database, sender, attempt, held, carried.map { it.pubKey }.toSet())
        settleCrossing(database, sender, held, attempt, event.id)
        advance(database, sender, attempt)
        database.confederationCeremonyDao().getAttempt(attempt.confederationId, attempt.id)!!
    }

    /** The line a signing writes in each seat group's room: what is signed, and whose word it is signed on. */
    private suspend fun endorsedLine(database: GizaDatabase, event: Event, vouchers: List<Event>): String =
        "Signing ${describe(event)}, endorsed by " + vouchers.map { ConfederationManager.nameOf(database, it.pubKey) }.joinToString()

    /**
     * Two attempts over one event -- two people in the order who both thought it their turn -- end in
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
        val parsed = ConfederationChangeStatements.parseVoucher(voucher) ?: return
        val held = held(database, parsed.confederation) ?: return
        if (ownSeats(database, held.plan, userPublicKey).none { it.group == voucher.pubKey }) return
        // Into the group's own room, where the group's role holders are (D2); its admins carry it on (D4).
        val room = database.chatRoomDao().findChatRoomById(voucher.pubKey)?.takeIf { it.chatRoom.mlsGroupState != null } ?: return
        database.withWriteTransaction {
            if (database.confederationCeremonyDao().getCarries(room.chatRoom.id).any { it.eventId == voucher.id }) return@withWriteTransaction
            carry(database, room, held.confederation.id, userPublicKey, listOf(voucher))
            ConfederationBridge.heardInRoom(database, room.chatRoom.id, ConfederationBridge.CarryScope.Signing(held.confederation.id), listOf(voucher), userPublicKey)
        }
    }

    // ---- inbound ---------------------------------------------------------------------------

    /**
     * Records a carried signing envelope heard in [localChatRoom] without signing or advancing
     * any attempt. Safe to invoke inside a Room `@Transaction` (e.g. `NostrDao.storeNostrEvent`)
     * for remote signers; follow up with [drainHeard] after the transaction releases.
     */
    suspend fun recordFromRoomOnly(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        innerEvent: Event,
        userPublicKey: HexKey,
    ): Boolean {
        if (innerEvent.kind != ConfederationSigningEvents.CARRIED) return false
        val confederationId = ConfederationSigningEvents.parseConfederation(innerEvent.tags) ?: return false
        val carried = ConfederationSigningEvents.decodeCarried(innerEvent.content) ?: return false
        val verified = carried.filter { it.verify() }
        if (verified.isEmpty()) return false
        ConfederationBridge.heardInRoom(database, localChatRoom.chatRoom.id, ConfederationBridge.CarryScope.Signing(confederationId), verified, userPublicKey)
        verified.forEach { signed ->
            if (signed.kind == ConfederationKinds.VOUCHER) {
                val held = held(database, confederationId) ?: return@forEach
                if (signed.pubKey in held.plan.groups && ConfederationChangeStatements.parseVoucher(signed)?.confederation == held.confederation.id) {
                    ConfederationProfileManager.recordVoucher(database, signed)
                }
            } else {
                hear(database, confederationId, signed)
            }
        }
        return true
    }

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
    ) = process(database, localChatRoom, innerEvent, userPublicKey, ConfederationActor.local(nostrPrivateKey))

    /** Suspending [ConfederationActor] variant of [process]. */
    suspend fun process(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        innerEvent: Event,
        userPublicKey: HexKey,
        actor: ConfederationActor,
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
        ConfederationBridge.heardInRoom(database, localChatRoom.chatRoom.id, ConfederationBridge.CarryScope.Signing(confederationId), verified, userPublicKey)
        val sender = Sender(actor)
        carried.forEach { receive(database, sender, confederationId, it, userPublicKey) }
    }

    /**
     * An envelope that came in through [inboxRoomId]'s inbox from another group's admin (D4): it has
     * crossed, so nobody of this group need carry it out, and where the group has seated members who
     * read no inbox it is owed into its room. With [nostrPrivateKey] it is acted on at once; without,
     * it is only filed, and acted on when its proposal, or the next message, arrives with a key.
     */
    suspend fun receiveFromInbox(database: GizaDatabase, inboxRoomId: String, rumor: Event, userPublicKey: HexKey, nostrPrivateKey: ByteArray?) =
        receiveFromInbox(database, inboxRoomId, rumor, userPublicKey, nostrPrivateKey?.let(ConfederationActor::local))

    /** Suspending [ConfederationActor] variant of [receiveFromInbox]. */
    suspend fun receiveFromInbox(database: GizaDatabase, inboxRoomId: String, rumor: Event, userPublicKey: HexKey, actor: ConfederationActor?) {
        val confederationId = ConfederationSigningEvents.parseConfederation(rumor.tags) ?: return
        val carried = ConfederationSigningEvents.decodeCarried(rumor.content)?.filter { it.verify() } ?: return
        ConfederationBridge.heardInInbox(database, inboxRoomId, ConfederationBridge.CarryScope.Signing(confederationId), carried, userPublicKey)
        if (actor == null) {
            carried.forEach { signed ->
                if (signed.kind == ConfederationKinds.VOUCHER) {
                    val held = held(database, confederationId) ?: return@forEach
                    if (signed.pubKey in held.plan.groups && ConfederationChangeStatements.parseVoucher(signed)?.confederation == held.confederation.id) {
                        ConfederationProfileManager.recordVoucher(database, signed)
                    }
                } else {
                    hear(database, confederationId, signed)
                }
            }
            return
        }
        val sender = Sender(actor)
        carried.forEach { receive(database, sender, confederationId, it, userPublicKey) }
    }

    /** Files [signed] as heard, and nothing more: for a path that holds no key to act with. */
    private suspend fun hear(database: GizaDatabase, confederationId: HexKey, signed: Event) {
        if (signed.kind !in ConfederationSigningEvents.SIGNED) return
        if (ConfederationSigningEvents.parseConfederation(signed.tags) != confederationId) return
        val attemptId = ConfederationSigningEvents.parseSessionId(signed.tags) ?: return
        val held = held(database, confederationId) ?: return
        val authorSeats = held.plan.seatsOf(signed.pubKey)
        if (authorSeats.isEmpty() || authorSeats.all { isKnownNonmember(database, it) }) return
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
    private suspend fun receive(database: GizaDatabase, sender: Sender, confederationId: HexKey, signed: Event, userPublicKey: HexKey) = locked(database, holdWriter = sender.actor.isLocalSigner) {
        if (!signed.verify()) {
            logger.w("A carried event ${signed.id.take(8)} does not verify as ${signed.pubKey.take(8)}'s; dropping")
            return@locked
        }
        if (signed.kind == ConfederationKinds.VOUCHER) {
            // A group's own signed word, whoever carried it.
            val held = held(database, confederationId) ?: return@locked
            if (signed.pubKey !in held.plan.groups) return@locked
            if (ConfederationChangeStatements.parseVoucher(signed)?.confederation != held.confederation.id) return@locked
            ConfederationProfileManager.recordVoucher(database, signed)
            return@locked
        }
        if (signed.kind !in ConfederationSigningEvents.SIGNED) return@locked
        if (ConfederationSigningEvents.parseConfederation(signed.tags) != confederationId) {
            logger.w("Signed message ${signed.id.take(8)} is about another confederation than its envelope; dropping")
            return@locked
        }
        val attemptId = ConfederationSigningEvents.parseSessionId(signed.tags) ?: return@locked
        val held = held(database, confederationId) ?: run {
            logger.i("Signing message for ${confederationId.take(12)}, which is no confederation here; dropping it")
            return@locked
        }
        val authorSeats = held.plan.seatsOf(signed.pubKey)
        if (authorSeats.isEmpty() || authorSeats.all { isKnownNonmember(database, it) }) {
            logger.w("Signing message ${signed.id.take(8)} from ${signed.pubKey.take(8)}, who holds no current seat here; dropping")
            return@locked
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
            database.confederationCeremonyDao().getAttempt(confederationId, attemptId)
        } ?: return@locked
        if (!attempt.isRunning) return@locked
        if (!record(database, held, attempt, signed)) return@locked
        advance(database, sender, attempt)
    }

    private suspend fun acceptProposal(
        database: GizaDatabase,
        sender: Sender,
        held: Held,
        innerEvent: Event,
        attemptId: String,
        userPublicKey: HexKey,
    ): ConfederationSigningAttempt? {
        database.confederationCeremonyDao().getAttempt(attemptId)?.let { existing ->
            if (existing.confederationId != held.confederation.id) {
                logger.w("Signing proposal $attemptId collides with an attempt of another confederation; dropping")
                return null
            }
            return existing
        }
        val proposerSeats = held.plan.seatsOf(innerEvent.pubKey)
        if (proposerSeats.isEmpty() || proposerSeats.all { isKnownNonmember(database, it) }) {
            logger.w("Signing proposal $attemptId from ${innerEvent.pubKey.take(8)}, who holds no current role here; dropping")
            return null
        }
        if (ownSeats(database, held.plan, userPublicKey).isEmpty()) return null
        val event = Event.fromJsonOrNull(innerEvent.content) ?: return null
        val attempt = ConfederationSigningAttempt(
            id = attemptId,
            confederationId = held.confederation.id,
            proposerPublicKey = innerEvent.pubKey,
            userPublicKey = userPublicKey,
            eventJson = event.toJson(),
        )
        val carriedVouchers = ConfederationSigningEvents.parseVouchers(innerEvent.tags)
        val resolvedChangeId = resolveChangeIdForProposal(
            vouchers = carriedVouchers,
            explicitChangeId = ConfederationSigningEvents.parseChangeId(innerEvent.tags),
        )
        if (resolvedChangeId != null) {
            carriedVouchers.forEach { voucher ->
                val parsed = ConfederationChangeStatements.parseVoucher(voucher)
                if (parsed != null &&
                    parsed.changeId == resolvedChangeId &&
                    parsed.eventId == event.id &&
                    parsed.confederation == held.confederation.id &&
                    voucher.pubKey in held.plan.groups
                ) {
                    ConfederationProfileManager.recordVoucher(database, voucher)
                }
            }
        }
        val now = nowEpochSeconds()
        val refusal = refusalOf(database, held, event, resolvedChangeId, now)
        if (refusal != null) {
            if (isTransientOutOfOrderRefusal(database, held, event, resolvedChangeId, carriedVouchers, now)) {
                logger.i("Deferring signing proposal $attemptId: waiting for change ${resolvedChangeId?.take(8)} endorsement state")
                return null
            }
            // Declined out loud and marked FAILED so a refused proposal is never left running
            // (and can never block follow-through of a legitimate change).
            logger.w("Signing proposal $attemptId refused: $refusal")
            database.confederationCeremonyDao().upsertAttempt(
                attempt.copy(
                    stage = ConfederationSigningStage.FAILED,
                    declinedAt = clock(),
                    failureReason = refusal,
                )
            )
            publishAvailability(database, sender, attempt, held, available = false)
            return database.confederationCeremonyDao().getAttempt(held.confederation.id, attemptId)
        }
        val change = ConfederationProfileManager.change(database, resolvedChangeId!!) ?: return null
        database.withWriteTransaction {
            database.confederationCeremonyDao().upsertAttempt(attempt)
            database.confederationCeremonyDao().insertSigningMessage(
                ConfederationSigningMessage(attempt.id, attempt.proposerPublicKey, ConfederationSigningEvents.PROPOSAL, resolvedChangeId)
            )
        }
        // Nobody is asked: each seat's group has already said, by its voucher or by not giving one
        // (docs/confederation-profile.md, D5; docs/confederation-proposals.md).
        val vouchers = vouchersFor(database, held, change, now)
        announce(
            database, attempt, ChatMessage.TYPE_CONFEDERATION_SIGNING_PROPOSED, endorsedLine(database, event, vouchers),
            MessageTime.claimed(innerEvent.createdAt, clock()),
        )
        publishAvailabilityByGroup(database, sender, attempt, held, vouchers.map { it.pubKey }.toSet())
        replayStoredMessages(database, held, attempt)
        settleCrossing(database, sender, held, attempt, event.id)
        return database.confederationCeremonyDao().getAttempt(held.confederation.id, attemptId)
    }

    /**
     * This person's answer for each of their seats, from what their groups said: yes where the seat's
     * group vouched for the event and this device can actually open its share for that seat, no
     * otherwise. Says it as approved or declined, so nobody is asked and a device whose host key
     * rotated (e.g. after re-pairing without restoring the old host seed) never volunteers for a
     * round it would later fail.
     */
    private suspend fun publishAvailabilityByGroup(database: GizaDatabase, sender: Sender, attempt: ConfederationSigningAttempt, held: Held, vouched: Set<HexKey>) {
        if (own(database, attempt, ConfederationSigningEvents.AVAILABILITY) != null) return
        val currentGroups = ownSeats(database, held.plan, attempt.userPublicKey).map { it.group }.toSet()
        val seats = held.plan.seatsOf(attempt.userPublicKey)
        val answers = seats.associate { seat ->
            val canOpenShare = seat.group in currentGroups && seat.group in vouched &&
                shareOf(held, seat, ConfederationRosterBuilder.hostSecretKey(sender.hostKeySeed, seat.group, held.plan.proposal.id)) != null
            seat.group to if (canOpenShare) ConfederationSigningEvents.YES else ConfederationSigningEvents.NO
        }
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
        val seats = held.plan.seatsOf(sender)
        if (seats.isEmpty() || seats.all { isKnownNonmember(database, it) }) return true
        val groups = seats.map { it.group }.toSet()
        val removedGroups = seats.filter { isKnownNonmember(database, it) }.map { it.group }.toSet()
        when (innerEvent.kind) {
            in ConfederationSigningEvents.PER_PERSON -> {
                if (groups.isEmpty()) return true
                val keys = ConfederationRitualEvents.decodeByGroup(innerEvent.content)?.keys ?: return true
                val wellFormed = if (innerEvent.kind == ConfederationSigningEvents.AVAILABILITY) {
                    keys == groups
                } else {
                    keys.isNotEmpty() && groups.containsAll(keys) && removedGroups.intersect(keys).isEmpty()
                }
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
                fail(
                    database, attempt, "Ended by ${ConfederationManager.nameOf(database, sender)}: ${innerEvent.content}",
                    MessageTime.claimed(innerEvent.createdAt, clock()),
                )
                return false
            }
        }
        return true
    }

    /**
     * After a restart: an attempt this device sent nonces in and has not finished cannot finish
     * now, since the nonces went with the process. Ends each out loud. Others are moved on.
     */
    suspend fun resumeRunning(database: GizaDatabase, userPublicKey: HexKey, nostrPrivateKey: ByteArray): Int =
        resumeRunning(database, userPublicKey, ConfederationActor.local(nostrPrivateKey))

    /** Suspending [ConfederationActor] variant of [resumeRunning]. */
    suspend fun resumeRunning(database: GizaDatabase, userPublicKey: HexKey, actor: ConfederationActor): Int = locked(database, holdWriter = actor.isLocalSigner) {
        val sender = Sender(actor)
        val running = database.confederationCeremonyDao().getRunningAttempts(userPublicKey)
        running.forEach { attempt ->
            runCatching { advance(database, sender, attempt) }
                .onFailure { if (it is CancellationException) throw it; logger.e("Could not resume signing attempt ${attempt.id}", it) }
        }
        running.size
    }

    /**
     * Opens any heard proposals that do not yet have an attempt and advances every running attempt
     * of [userPublicKey] from stored heard messages, outside any Room `@Transaction`.
     */
    suspend fun drainHeard(database: GizaDatabase, userPublicKey: HexKey, actor: ConfederationActor): Int {
        val sender = Sender(actor)
        val dao = database.confederationCeremonyDao()
        var acted = 0

        dao.getUnopenedHeardProposals(ConfederationSigningEvents.PROPOSAL).forEach { heard ->
            val event = Event.fromJsonOrNull(heard.eventJson) ?: return@forEach
            runCatching {
                receive(database, sender, heard.confederationId, event, userPublicKey)
                acted++
            }.onFailure {
                if (it is CancellationException) throw it
                logger.e("Could not open heard signing proposal ${heard.sessionId}", it)
            }
        }

        locked(database, holdWriter = actor.isLocalSigner) {
            dao.getRunningAttempts(userPublicKey).forEach { attempt ->
                runCatching {
                    val held = held(database, attempt.confederationId) ?: return@forEach
                    replayStoredMessages(database, held, attempt)
                    advance(database, sender, attempt)
                    acted++
                }.onFailure {
                    if (it is CancellationException) throw it
                    logger.e("Could not advance signing attempt ${attempt.id} from heard messages", it)
                }
            }
        }
        return acted
    }

    /**
     * Re-evaluates deferred heard proposals for [confederationId] once their 9435 change and
     * endorsements may have arrived, opening any that are now valid.
     */
    internal suspend fun reopenDeferredProposals(
        database: GizaDatabase,
        confederationId: HexKey,
        userPublicKey: HexKey,
        actor: ConfederationActor,
    ): Int {
        val sender = Sender(actor)
        var reopened = 0
        database.confederationCeremonyDao()
            .getUnopenedHeardProposals(ConfederationSigningEvents.PROPOSAL)
            .filter { it.confederationId == confederationId }
            .forEach { heard ->
                val event = Event.fromJsonOrNull(heard.eventJson) ?: return@forEach
                runCatching {
                    receive(database, sender, heard.confederationId, event, userPublicKey)
                    reopened++
                }.onFailure {
                    if (it is CancellationException) throw it
                    logger.e("Could not reopen deferred signing proposal ${heard.sessionId}", it)
                }
            }
        return reopened
    }

    internal suspend fun expireIfStalled(
        database: GizaDatabase,
        requested: ConfederationSigningAttempt,
        actor: ConfederationActor,
        now: Instant,
    ): Boolean = locked(database, holdWriter = actor.isLocalSigner) {
        val attempt = database.confederationCeremonyDao().getAttempt(requested.confederationId, requested.id) ?: return@locked false
        if (!attempt.isRunning) return@locked false
        val kinds = when (attempt.stage) {
            ConfederationSigningStage.AWAITING_APPROVAL, ConfederationSigningStage.SELECTING ->
                setOf(ConfederationSigningEvents.PROPOSAL, ConfederationSigningEvents.AVAILABILITY)
            ConfederationSigningStage.NONCES -> setOf(ConfederationSigningEvents.SESSION, ConfederationSigningEvents.NONCES)
            ConfederationSigningStage.CONFIRMING -> setOf(ConfederationSigningEvents.CONFIRMATIONS)
            ConfederationSigningStage.SIGNING -> setOf(ConfederationSigningEvents.PARTIALS)
            ConfederationSigningStage.COMPLETE, ConfederationSigningStage.FAILED -> emptySet()
        }
        val lastActivity = database.confederationCeremonyDao().getSigningMessages(attempt.id)
            .filter { it.kind in kinds }
            .maxOfOrNull { it.receivedAt }
            ?.let { maxOf(it, attempt.updatedAt) }
            ?: attempt.updatedAt
        if (now < lastActivity + ConfederationChangeFollowThrough.WAIT_PER_PLACE) return@locked false
        val round = when (attempt.stage) {
            ConfederationSigningStage.AWAITING_APPROVAL, ConfederationSigningStage.SELECTING -> "selection"
            ConfederationSigningStage.NONCES -> "nonce collection"
            ConfederationSigningStage.CONFIRMING -> "confirmation"
            ConfederationSigningStage.SIGNING -> "signing"
            else -> return@locked false
        }
        failOut(database, Sender(actor), attempt, "The signing attempt timed out during $round", now)
        true
    }

    // ---- the rounds ----------------------------------------------------------------------------

    private suspend fun advance(database: GizaDatabase, sender: Sender, requested: ConfederationSigningAttempt) {
        val hostKeySeed = sender.hostKeySeed
        val attempt = database.confederationCeremonyDao().getAttempt(requested.confederationId, requested.id)?.takeIf { it.isRunning } ?: return
        val held = held(database, attempt.confederationId) ?: return
        val me = attempt.userPublicKey
        val plan = held.plan
        if (ownSeats(database, plan, me).isEmpty()) {
            return failOut(database, sender, attempt, "This device no longer holds any of its seat groups")
        }
        val event = Event.fromJson(attempt.eventJson)
        val message = ByteVector32(event.id)
        val now = nowEpochSeconds()
        val changeId = resolveAttemptChangeId(database, attempt)
        val refusal = refusalOf(database, held, event, changeId, now)
        if (refusal != null) {
            return failOut(database, sender, attempt, refusal)
        }
        val change = ConfederationProfileManager.change(database, changeId!!)
            ?: return failOut(database, sender, attempt, THROUGH_GROUPS)

        if (own(database, attempt, ConfederationSigningEvents.AVAILABILITY) == null) {
            val vouched = vouchersFor(database, held, change, now).map { it.pubKey }.toSet()
            publishAvailabilityByGroup(database, sender, attempt, held, vouched)
        }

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
        selected.firstOrNull { isKnownNonmember(database, it) }?.let { seat ->
            return failOut(database, sender, attempt, "${ConfederationManager.nameOf(database, seat.admin)} is no longer in ${ConfederationManager.nameOf(database, seat.group)}")
        }
        val people = selected.map { it.admin }.distinct()
        val mine = selected.filter { it.admin == me }
        val host = { seat: ConfederationRosterBuilder.Seat -> ConfederationRosterBuilder.hostSecretKey(hostKeySeed, seat.group, plan.proposal.id) }

        // 2. Each selected role's nonce, made now and held in memory only.
        if (mine.isNotEmpty() && own(database, attempt, ConfederationSigningEvents.NONCES) == null) {
            val nonces = mine.associate { seat ->
                val share = shareOf(held, seat, host(seat)) ?: return failOut(database, sender, attempt, "This device's share no longer opens")
                val signer = ConfederationSigning.generateNonce(session, seat.roleId, share, ByteVector32(RandomInstance.bytes(32)))
                    .rightOrFail { return failOut(database, sender, attempt, "A nonce could not be made: $it") }
                signers[signerKey(me, attempt.confederationId, attempt.id, seat.roleId)] = signer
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
                val signer = signers[signerKey(me, attempt.confederationId, attempt.id, seat.roleId)] ?: return failOut(database, sender, attempt, RESTARTED)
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
                val signer = signers.remove(signerKey(me, attempt.confederationId, attempt.id, seat.roleId)) ?: return failOut(database, sender, attempt, RESTARTED)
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
        val preCheckChangeId = resolveAttemptChangeId(database, attempt)
        refusalOf(database, held, event, preCheckChangeId, nowEpochSeconds())?.let { refusal ->
            return failOut(database, sender, attempt, refusal)
        }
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
        beforeCompleteCommitForTest?.invoke(attempt)

        // Atomically re-check refusal/withdrawal/expiry and commit COMPLETE + signed event under
        // Room's single writer transaction. Remote signers do not hold the writer across network
        // signing rounds, so this short local-only transaction closes the race where a withdrawal
        // lands between the pre-check and completion without starving concurrent writers.
        var completed = false
        val atomicRefusal: String? = database.useWriterConnection { transactor ->
            transactor.immediateTransaction {
                val current = database.confederationCeremonyDao().getAttempt(attempt.confederationId, attempt.id) ?: attempt
                if (!current.isRunning) return@immediateTransaction null
                session.signers.mapNotNull { held.plan.seatOf(it) }.firstOrNull { isKnownNonmember(database, it) }?.let { seat ->
                    return@immediateTransaction "${ConfederationManager.nameOf(database, seat.admin)} is no longer in ${ConfederationManager.nameOf(database, seat.group)}"
                }
                val changeId = resolveAttemptChangeId(database, current)
                refusalOf(database, held, event, changeId, nowEpochSeconds())?.let { refusal ->
                    return@immediateTransaction refusal
                }
                update(database, current) { it.copy(stage = ConfederationSigningStage.COMPLETE, signedEventJson = signed.toJson()) }
                announce(
                    database, current,
                    when (signed.kind) {
                        MetadataEvent.KIND -> ChatMessage.TYPE_GROUP_PROFILE_SIGNED
                        ConfederationCharterEvent.KIND -> ChatMessage.TYPE_CONFEDERATION_FORMED
                        else -> ChatMessage.TYPE_GROUP_POST_SIGNED
                    },
                    "The confederation signed ${describe(signed)}",
                    clock(),
                )
                // The charter is the confederation's public statement: filed as Part A's events are, and
                // owed to relays by the device that proposed it (D9), where the member groups' devices hear it.
                if (signed.kind == ConfederationCharterEvent.KIND) {
                    ConfederationManager.record(database, signed)
                    if (current.proposerPublicKey == current.userPublicKey) database.confederationDao().markOwn(signed.id, current.id)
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
                    database.confederationDao().markOwn(signed.id, current.id)
                }
                // A profile its groups decided: filed under the confederation beside the change it came from,
                // and owed to relays by the device that started the signing (docs/confederation-profile.md, D7).
                if (signed.kind == MetadataEvent.KIND) {
                    ConfederationProfileManager.recordProfile(database, signed, changeId)
                    // Owed by every device that signed it, not only the one that started it: the same event
                    // from several devices is one event to a relay, and nobody waits on one phone (D7, as built).
                    database.confederationDao().markOwn(signed.id, current.id)
                }
                completed = true
                null
            }
        }
        if (atomicRefusal != null) {
            return failOut(database, sender, attempt, atomicRefusal)
        }
        if (completed) {
            logger.i("Confederation ${held.confederation.id.take(12)} signed ${signed.id.take(8)}")
        }
    }

    // ---- helpers ---------------------------------------------------------------------------

    /** The roles available to sign, by role: true for a yes, false for a no. Missing for a person who has not said. */
    private suspend fun availability(database: GizaDatabase, attempt: ConfederationSigningAttempt, plan: Plan): Map<ConfederationRoleId, Boolean> =
        plan.people.flatMap { person ->
            val said = database.confederationCeremonyDao().getSigningMessage(attempt.id, person, ConfederationSigningEvents.AVAILABILITY)
                ?.let { ConfederationRitualEvents.decodeByGroup(it.payload) } ?: return@flatMap emptyList()
            plan.seatsOf(person).mapNotNull { seat ->
                said[seat.group]?.let { answer ->
                    seat.roleId to (answer == ConfederationSigningEvents.YES && !isKnownNonmember(database, seat))
                }
            }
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
        val signed = sign(sender, attempt, kind, content)
        database.withWriteTransaction {
            queue(database, attempt, signed)
            database.confederationCeremonyDao().insertSigningMessage(ConfederationSigningMessage(attempt.id, attempt.userPublicKey, kind, content))
        }
    }

    private suspend fun sign(
        sender: Sender,
        attempt: ConfederationSigningAttempt,
        kind: Kind,
        content: String,
        extraTags: List<Array<String>> = emptyList(),
    ): Event {
        val tags = (listOf(ConfederationSigningEvents.sessionTag(attempt.id), ConfederationSigningEvents.confederationTag(attempt.confederationId)) + extraTags).toTypedArray()
        val signed = sender.signer.sign<Event>(Clock.System.now().epochSeconds, kind, tags, content)
        check(signed.pubKey == attempt.userPublicKey) { "A signing message has to be signed by the person whose attempt it is" }
        return signed
    }

    private suspend fun queue(database: GizaDatabase, attempt: ConfederationSigningAttempt, signed: Event) {
        val held = held(database, attempt.confederationId) ?: return
        val rooms = roomsFor(database, held, attempt.userPublicKey)
        if (rooms.isEmpty()) logger.w("Signing message kind ${signed.kind} for ${attempt.id.take(8)}: this device holds none of its owner's groups' rooms, so it goes nowhere")
        rooms.forEach { room ->
            carry(database, room, attempt.confederationId, attempt.userPublicKey, listOf(signed))
            // This device's owner may be one of the group's admins, who carry it on (D4).
            ConfederationBridge.heardInRoom(database, room.chatRoom.id, ConfederationBridge.CarryScope.Signing(attempt.confederationId), listOf(signed), attempt.userPublicKey)
        }
    }

    private suspend fun broadcast(
        database: GizaDatabase,
        sender: Sender,
        attempt: ConfederationSigningAttempt,
        kind: Kind,
        content: String,
    ) {
        val signed = sign(sender, attempt, kind, content)
        database.withWriteTransaction { queue(database, attempt, signed) }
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
        database.confederationCeremonyDao().getHeardForSession(attempt.confederationId, attempt.id)
            .filter { it.kind != ConfederationSigningEvents.PROPOSAL }
            .forEach { heard ->
                val event = Event.fromJsonOrNull(heard.eventJson) ?: return@forEach
                if (!event.verify() ||
                    ConfederationSigningEvents.parseConfederation(event.tags) != attempt.confederationId ||
                    ConfederationSigningEvents.parseSessionId(event.tags) != attempt.id
                ) return@forEach
                val current = database.confederationCeremonyDao().getAttempt(attempt.confederationId, attempt.id) ?: return
                if (!record(database, held, current, event)) return
            }
    }

    private inline fun <T> Either<Throwable, T>.rightOrFail(onLeft: (String) -> Nothing): T = when (this) {
        is Either.Right -> value
        is Either.Left -> onLeft(value.message ?: value.toString())
    }

    private suspend fun update(
        database: GizaDatabase,
        attempt: ConfederationSigningAttempt,
        at: Instant = Clock.System.now(),
        transform: (ConfederationSigningAttempt) -> ConfederationSigningAttempt,
    ): ConfederationSigningAttempt {
        val current = database.confederationCeremonyDao().getAttempt(attempt.confederationId, attempt.id) ?: attempt
        val next = transform(current).copy(updatedAt = at)
        database.confederationCeremonyDao().upsertAttempt(next)
        return next
    }

    private suspend fun moveTo(database: GizaDatabase, attempt: ConfederationSigningAttempt, stage: ConfederationSigningStage) {
        if (attempt.stage != stage) update(database, attempt) { it.copy(stage = stage) }
    }

    private suspend fun failOut(
        database: GizaDatabase,
        sender: Sender,
        attempt: ConfederationSigningAttempt,
        reason: String,
        at: Instant = Clock.System.now(),
    ) {
        try {
            broadcast(database, sender, attempt, ConfederationSigningEvents.FAILURE, reason)
        } finally {
            fail(database, attempt, reason, at)
        }
    }

    private suspend fun fail(
        database: GizaDatabase,
        attempt: ConfederationSigningAttempt,
        reason: String,
        at: Instant = Clock.System.now(),
    ) {
        val current = database.confederationCeremonyDao().getAttempt(attempt.confederationId, attempt.id) ?: attempt
        if (!current.isRunning) return
        // Whatever this device was holding for the attempt goes with it.
        signers.keys.filter { it.startsWith("${current.userPublicKey}/${current.confederationId}/${current.id}/") }.forEach { signers.remove(it)?.abort() }
        update(database, current, at) { it.copy(stage = ConfederationSigningStage.FAILED, failureReason = reason) }
        logger.w("Signing attempt ${attempt.id} failed: $reason")
        announce(database, current, ChatMessage.TYPE_CONFEDERATION_SIGNING_FAILED, "The confederation did not sign: $reason", at)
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
    private suspend fun announce(
        database: GizaDatabase,
        attempt: ConfederationSigningAttempt,
        type: String,
        content: String,
        // The proposal's time for a proposal heard from another seat; this device's clock for
        // what it did or concluded (docs/message-timestamps.md, Phase 2).
        at: Instant,
    ) {
        val held = held(database, attempt.confederationId) ?: return
        roomsFor(database, held, attempt.userPublicKey).forEach { room ->
            database.chatMessageDao().upsert(
                ChatMessage(
                    // The attempt, so the line opens it. Not a FROST session: the column has no key
                    // onto one, and the transcript reads it by the line's type.
                    frostSigningSessionId = attempt.id,
                    senderPublicKey = attempt.proposerPublicKey,
                    isUserMessage = false,
                    giftWrapPayloadId = null,
                    marmotGroupEventId = null,
                    marmotInnerEventId = null,
                    chatRoomId = room.chatRoom.id,
                    content = content,
                    messageType = type,
                    createdAt = at,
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
