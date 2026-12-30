package mobi.giza.compose.managers

import mobi.giza.compose.nostr.MessageTime
import mobi.giza.compose.database.repository.DisappearingSettingsStore
import androidx.room3.withWriteTransaction
import co.touchlab.kermit.Logger
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.ByteVector64
import fr.acinq.bitcoin.Crypto
import fr.acinq.bitcoin.PublicKey
import fr.acinq.bitcoin.crypto.confederation.ConfederationBroadcast
import fr.acinq.bitcoin.crypto.confederation.ConfederationCiphertexts
import fr.acinq.bitcoin.crypto.confederation.ConfederationDealerRecord
import fr.acinq.bitcoin.crypto.confederation.ConfederationDkg
import fr.acinq.bitcoin.crypto.confederation.ConfederationDkgDealing
import fr.acinq.bitcoin.crypto.confederation.ConfederationFault
import fr.acinq.bitcoin.crypto.confederation.ConfederationKeyState
import fr.acinq.bitcoin.crypto.confederation.ConfederationRoleId
import fr.acinq.bitcoin.crypto.confederation.ConfederationRoster
import fr.acinq.bitcoin.crypto.confederation.ConfederationTransition
import fr.acinq.bitcoin.utils.Either
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mobi.giza.compose.database.GENESIS_AT
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ConfederationCeremony
import mobi.giza.compose.database.model.ConfederationCeremonyHeard
import mobi.giza.compose.database.model.ConfederationCeremonyMessage
import mobi.giza.compose.database.model.ConfederationCeremonyStage
import mobi.giza.compose.database.model.GiftWrapPayload
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.confederation.ConfederationAdminList
import mobi.giza.compose.nostr.confederation.ConfederationAttestation
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.confederation.ConfederationProposalState
import mobi.giza.compose.nostr.confederation.ConfederationRitualEvents
import mobi.giza.compose.nostr.confederation.ConfederationRitualEvents.Basis
import mobi.giza.compose.nostr.confederation.ConfederationRosterBuilder
import mobi.giza.compose.nostr.confederation.ConfederationRosterBuilder.Plan
import mobi.giza.compose.nostr.confederation.ConfederationSigningEvents
import mobi.giza.compose.nostr.confederation.ConfederationStatements
import mobi.giza.compose.nostr.confederation.ConfederationStatus

/**
 * Runs a confederation's key ceremony across devices, one person per device (docs/confederation.md,
 * Phase 11), over upstream's `ConfederationDkg`, with nobody coordinating it
 * (docs/confederation-without-coordinator.md, D8 to D10).
 *
 * The shape is `ChillDkgRitualManager`'s and for its reasons. Every step is a pure function of what
 * this device has stored, so [advance] decides what to do next from which messages exist, never
 * from the stage, and a device that dies between rounds picks up on the next message or the next
 * [resumeRunning]. Nobody is asked anything: a member's device joins on its own once every group has
 * accepted, since their group's signed acceptance already named them ([joinOnItsOwn],
 * docs/confederation-auto-join.md), and the rounds after it run by themselves
 * (docs/automatic-key-ceremony.md).
 *
 * What a coordinator did is done on every device:
 *
 * - **The opening** is the basis each device builds from the statements its groups' inboxes opened.
 *   The ceremony's id, its room and its roster follow from it, the same on every device holding
 *   the same statements. A device that holds different ones builds a different attestation, which
 *   every 30381 carries, and the ceremony ends naming the group whose statement differs (D3).
 * - **The session seed** is derived from every person's contribution in their 30381 (D9).
 * - **The broadcast** is computed by every device from the dealings it holds; it takes no secret.
 *   Each 30384 carries its hash, so two devices that were dealt different things find out by name.
 *
 * **No room of its own** (docs/confederation-dkg-inboxes.md). Each person's messages are signed events
 * written into the Marmot room of each group they hold a seat in; each group's admins carry them, one
 * at a time in order, to every member group's inbox ([ConfederationBridge]). Every person in a
 * ceremony is an admin of their groups and reads their inbox, so nothing has to be carried back in.
 *
 * WARNING: upstream's confederation module is experimental and unaudited.
 */
object ConfederationRitualManager {
    private val logger = Logger.withTag("ConfederationRitualManager")

    const val ABANDONED = "Abandoned by a participant"

    /**
     * One join at a time on a device, whoever asked: the device on its own or a person's tap. Two at
     * once would each make the ceremony with its own random seed and send a 30381 for it, and two
     * different signed host-key messages from one person fail the ceremony as an equivocation.
     */
    private val joining = Mutex()
    private val advancing = Mutex()

    internal var beforeCompleteCommitForTest: (suspend (ConfederationCeremony) -> Unit)? = null
    internal var afterCompletionCommitForTest: (suspend (ConfederationCeremony) -> Unit)? = null
    internal var afterFailurePersistForTest: (() -> Unit)? = null
    internal var beforeMessageCommitForTest: (suspend () -> Unit)? = null

    // ---- what a ceremony is built from ------------------------------------------------------

    /**
     * The basis for [proposalId] from what this device holds: the proposal and every other group's
     * acceptance, once every group has accepted. Left, with a reason, before that.
     */
    suspend fun basisFor(database: GizaDatabase, proposalId: HexKey): Either<String, Basis> {
        val status = ConfederationManager.status(database, proposalId)
            ?: return Either.Left("This device does not hold the proposal")
        if (status.state != ConfederationProposalState.ACCEPTED) return Either.Left("Not every group has accepted the proposal")
        val proposalRow = database.confederationDao().getEvent(proposalId) ?: return Either.Left("This device does not hold the proposal")
        val acceptances = status.proposal.othersThan(status.proposal.proposingGroup).sorted().map { group ->
            val answer = status.acceptances[group] ?: return Either.Left("No acceptance from ${ConfederationManager.nameOf(database, group)}")
            database.confederationDao().getEvent(answer.id)?.eventJson ?: return Either.Left("No acceptance from ${ConfederationManager.nameOf(database, group)}")
        }
        return Either.Right(Basis(proposalRow.eventJson, acceptances))
    }

    /** The roster's plan from a basis alone: the proposal's own admins and each acceptance's. */
    fun planFrom(basis: Basis): Either<String, Plan> {
        val proposal = Event.fromJsonOrNull(basis.proposalJson)?.let(ConfederationStatements::parseProposal)
            ?: return Either.Left("The proposal cannot be read")
        val lists = mutableMapOf<HexKey, ConfederationAdminList>(proposal.proposingGroup to proposal.proposerAdmins)
        val ids = mutableMapOf(proposal.proposingGroup to proposal.id)
        basis.acceptanceJsons.forEach { json ->
            val answer = Event.fromJsonOrNull(json)?.let(ConfederationStatements::parseAnswer)
                ?.takeIf { it.isAcceptance && it.answers(proposal) }
                ?: return Either.Left("An acceptance cannot be read, or does not answer the proposal")
            lists[answer.group] = answer.admins!!
            ids[answer.group] = answer.id
        }
        return when (val planned = ConfederationRosterBuilder.plan(proposal, lists, ids)) {
            is Either.Left -> Either.Left(planned.value.reason)
            is Either.Right -> Either.Right(planned.value)
        }
    }

    /** The plan [ceremony] runs over, or null if its basis no longer reads. */
    fun planOf(ceremony: ConfederationCeremony): Plan? =
        Basis.decode(ceremony.basisJson)?.let { planFrom(it) as? Either.Right }?.value

    /**
     * The groups and seats [proposalId]'s ceremony is carried between (docs/confederation-dkg-inboxes.md,
     * Phase 4), from the statements alone: what a group's admin carries by, whether or not they have
     * joined. Null until every group has accepted on this device.
     */
    internal suspend fun carryPlan(database: GizaDatabase, proposalId: HexKey): Plan? =
        (basisFor(database, proposalId) as? Either.Right)?.value?.let { planFrom(it) as? Either.Right }?.value

    /**
     * Where [userPublicKey]'s ceremony messages go: the room of every group they hold a seat in, that
     * this device holds as a Marmot room. Each group's admins carry them on.
     */
    private suspend fun roomsFor(database: GizaDatabase, plan: Plan, userPublicKey: HexKey): List<LocalChatRoom> =
        plan.seatsOf(userPublicKey).map { it.group }.distinct()
            .mapNotNull { group -> database.chatRoomDao().findChatRoomById(group)?.takeIf { it.chatRoom.mlsGroupState != null } }

    private suspend fun adminChange(database: GizaDatabase, plan: Plan): String? {
        plan.groups.forEach { group ->
            val room = database.chatRoomDao().findChatRoomById(group) ?: return@forEach
            val listed = plan.adminLists.getValue(group)
            val admins = RoomAdmins.of(database, group)?.admins ?: return@forEach
            val threshold = FrostSigningManager.completedKey(database, group, room.chatRoom.userPublicKey)?.threshold
            if (admins.map { it.lowercase() }.sorted() != listed.admins || (threshold != null && threshold != listed.threshold)) {
                return "The admins of ${ConfederationManager.nameOf(database, group)} have changed since it accepted"
            }
        }
        return null
    }

    /**
     * Everything a person checks before they would join, as a reason or the roster's plan: the
     * basis plans, the statements are accepted in time and nothing this device holds rejects or
     * withdraws them, [userPublicKey] holds a role, and each group this device is in still has the
     * admins and threshold it accepted with.
     */
    internal suspend fun eligibility(database: GizaDatabase, basis: Basis, userPublicKey: HexKey): Either<String, Plan> {
        val plan = when (val planned = planFrom(basis)) {
            is Either.Left -> return Either.Left(planned.value)
            is Either.Right -> planned.value
        }
        if (userPublicKey !in plan.people) return Either.Left("This device's owner holds no role in the confederation")
        val held = ConfederationManager.status(database, plan.proposal.id)?.state
        if (held != ConfederationProposalState.ACCEPTED) return Either.Left("Not every group has accepted the proposal")

        // The admins on their own, so a member who holds no share -- and so cannot read the
        // threshold the group signs with -- still checks who its group put forward. The
        // threshold is compared wherever this device can read it.
        adminChange(database, plan)?.let { return Either.Left(it) }
        // Every message has to fit one envelope a relay takes (docs/confederation-dkg-inboxes.md, Phase 0).
        val largest = largestMessageBytes(plan)
        if (largest.second > ConfederationKinds.MAX_CARRIED_BYTES) {
            return Either.Left(
                "This confederation has too many admins for ${ConfederationManager.nameOf(database, largest.first)}, " +
                    "who sits in ${plan.seatsOf(largest.first).size} of its groups, to send their part",
            )
        }
        // The rounds are read through the groups' inboxes, and written into the groups' rooms.
        plan.seatsOf(userPublicKey).map { it.group }.distinct().forEach { group ->
            if (ConfederationManager.announcedInboxKey(database, group, userPublicKey) == null) {
                return Either.Left("This device can't read the groups' messages yet. Set up ${ConfederationManager.nameOf(database, group)}'s inbox first.")
            }
            if (database.chatRoomDao().findChatRoomById(group)?.chatRoom?.mlsGroupState == null) {
                return Either.Left("This device doesn't hold ${ConfederationManager.nameOf(database, group)}'s room")
            }
        }
        return Either.Right(plan)
    }

    /**
     * The person whose dealings message is the largest this roster makes, and its size in bytes as a
     * signed event: one role's 30382 value is exactly `2 · (205 + 33T + Σ_g (4 + 33(t_g − 1)) + 32R) + 99`
     * bytes (docs/confederation-dkg-inboxes.md, Phase 0, check 3), a person sends one for each seat, and
     * the event around them, its id, key, signature and three tags, is under 600.
     */
    internal fun largestMessageBytes(plan: Plan): Pair<HexKey, Int> {
        val sizes = dealingSizes(plan)
        val perRole = 2 * (sizes.first + sizes.second) + 99
        return plan.people.map { person -> person to plan.seatsOf(person).size * perRole + 600 }.maxBy { it.second }
    }

    private fun dealingSizes(plan: Plan): Pair<Int, Int> {
        val inner = plan.groups.sumOf { 4 + 33 * (plan.adminLists.getValue(it).threshold - 1) }
        return (205 + 33 * plan.proposal.threshold + inner) to 32 * plan.seats.size
    }

    // ---- joining, and trying again ----------------------------------------------------------

    /** Whether this ceremony is waiting on its member to join. */
    fun isAwaitingJoin(ceremony: ConfederationCeremony): Boolean = ceremony.isRunning && ceremony.approvedAt == null

    /**
     * The roster [userPublicKey] would join [proposalId]'s ceremony over, or why they cannot: what
     * [join] checks before it makes anything. Lets a screen offer the join on a device that holds
     * no ceremony yet, since nothing is made here until its owner joins.
     */
    suspend fun joinable(database: GizaDatabase, proposalId: HexKey, userPublicKey: HexKey): Either<String, Plan> =
        when (val built = basisFor(database, proposalId)) {
            is Either.Left -> built
            is Either.Right -> eligibility(database, built.value, userPublicKey)
        }

    /**
     * Joins the key ceremony for [proposalId] as [userPublicKey]: the one thing a member is asked,
     * offered to every admin of every group once every group has accepted (D7). Makes the ceremony
     * and its room here, sends this person's 30381, and replays what others sent first.
     *
     * After a failed or abandoned attempt it joins the next one: that is **Try again** (D10). A
     * running or finished ceremony is returned as it is. Throws, with a reason a person can read,
     * when this device cannot take part.
     */
    suspend fun join(database: GizaDatabase, proposalId: HexKey, userPublicKey: HexKey, nostrPrivateKey: ByteArray): ConfederationCeremony =
        join(database, proposalId, userPublicKey, ConfederationActor.local(nostrPrivateKey))

    /** Suspending [ConfederationActor] variant supporting both local keys and NIP-46 remote signers. */
    suspend fun join(database: GizaDatabase, proposalId: HexKey, userPublicKey: HexKey, actor: ConfederationActor): ConfederationCeremony =
        joining.withLock { joinLocked(database, proposalId, userPublicKey, actor) }

    private suspend fun joinLocked(database: GizaDatabase, proposalId: HexKey, userPublicKey: HexKey, actor: ConfederationActor): ConfederationCeremony {
        val latest = database.confederationCeremonyDao().getLatestForProposal(proposalId)?.takeIf { it.userPublicKey == userPublicKey }
        if (latest != null && latest.stage == ConfederationCeremonyStage.COMPLETE) return latest
        if (latest != null && latest.isRunning) {
            if (latest.approvedAt == null) update(database, latest) { it.copy(approvedAt = Clock.System.now()) }
            advance(database, latest.id, actor)
            return database.confederationCeremonyDao().getCeremony(latest.id)!!
        }

        val basis = when (val built = basisFor(database, proposalId)) {
            is Either.Left -> throw IllegalStateException(built.value)
            is Either.Right -> built.value
        }
        val plan = when (val checked = eligibility(database, basis, userPublicKey)) {
            is Either.Left -> throw IllegalStateException(checked.value)
            is Either.Right -> checked.value
        }
        val attempt = (latest?.attempt ?: 0) + 1

        // No room is made: the rounds go into the person's own groups' rooms (docs/confederation-dkg-inboxes.md).
        val ceremony = newCeremony(userPublicKey, basis, plan, attempt).copy(approvedAt = Clock.System.now())
        database.confederationCeremonyDao().upsert(ceremony)
        announce(
            database, ceremony, ChatMessage.TYPE_CONFEDERATION_CEREMONY_STARTED,
            if (attempt == 1) "The confederation's key ceremony started" else "The confederation's key ceremony started again, as attempt $attempt",
            at = Clock.System.now(),
        )
        replayStoredMessages(database, ceremony, actor)
        database.confederationCeremonyDao().getCeremony(ceremony.id)?.takeIf { it.isRunning }?.let {
            advance(database, it.id, actor)
        }
        return database.confederationCeremonyDao().getCeremony(ceremony.id)!!
    }

    /** How often [observeAndJoin] looks again with nothing new: what lets a device join once it can, such as when its inbox key is announced. */
    private val LOOK_AGAIN = 1.minutes

    /**
     * Joins on its own for as long as it runs (docs/confederation-auto-join.md): whenever a statement
     * is filed, a ceremony message is heard or a ceremony ends, and every [LOOK_AGAIN] besides.
     */
    suspend fun observeAndJoin(database: GizaDatabase, userPublicKey: HexKey, nostrPrivateKey: ByteArray) =
        observeAndJoin(database, userPublicKey, ConfederationActor.local(nostrPrivateKey))

    /** Suspending [ConfederationActor] variant of [observeAndJoin]. */
    suspend fun observeAndJoin(database: GizaDatabase, userPublicKey: HexKey, actor: ConfederationActor) {
        val ticks: Flow<Unit> = flow { while (true) { emit(Unit); delay(LOOK_AGAIN) } }
        merge(
            ticks,
            database.confederationDao().observeProposals().map { },
            database.confederationCeremonyDao().observeCeremonyActivity().map { },
        ).conflate().collect {
            try {
                joinOnItsOwn(database, userPublicKey, actor)
                drainHeard(database, userPublicKey, actor)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logger.e("Could not look for key ceremonies to join", e)
            }
        }
    }

    /**
     * Joins, as [userPublicKey], every ceremony this device should join without asking anyone
     * (docs/confederation-auto-join.md), and returns the ceremonies it joined. See [shouldJoinOnItsOwn]
     * for which. A join that fails is logged and left for the next pass or the button.
     */
    suspend fun joinOnItsOwn(database: GizaDatabase, userPublicKey: HexKey, nostrPrivateKey: ByteArray): List<ConfederationCeremony> =
        joinOnItsOwn(database, userPublicKey, ConfederationActor.local(nostrPrivateKey))

    /** Suspending [ConfederationActor] variant of [joinOnItsOwn]. */
    suspend fun joinOnItsOwn(database: GizaDatabase, userPublicKey: HexKey, actor: ConfederationActor): List<ConfederationCeremony> =
        database.confederationDao().getProposals().mapNotNull { row ->
            try {
                if (!shouldJoinOnItsOwn(database, row.id, userPublicKey)) return@mapNotNull null
                join(database, row.id, userPublicKey, actor).also {
                    logger.i { "Joined the key ceremony for ${row.id.take(8)} on its own, as attempt ${it.attempt}" }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logger.e("Could not join the key ceremony for ${row.id.take(8)} on its own", e)
                null
            }
        }

    /**
     * Whether [userPublicKey]'s device joins [proposalId]'s ceremony now, with nobody asked:
     *
     * - **the first attempt**, once every group has accepted and [joinable] passes. Their group's
     *   quorum signed an acceptance that names them as one of its admins, and every admin must
     *   join for the ceremony to finish, so a tap could only ever say yes or stall everybody. The
     *   way to say no is the group's answer, or **Abandon** once it runs;
     * - **a ceremony made by an older build** that is still waiting on its member's tap;
     * - **a retry somebody else started**: after this device's attempt `k` failed or was abandoned,
     *   once it holds a message for attempt `k + 1` signed by another person in the roster.
     *   It never starts `k + 1` itself. A failure that repeats -- a group that told two groups
     *   different things -- would otherwise go round on every device for good; a person pressing
     *   **Try again** is the decision, and everybody else follows it.
     */
    suspend fun shouldJoinOnItsOwn(database: GizaDatabase, proposalId: HexKey, userPublicKey: HexKey): Boolean {
        if (ConfederationManager.status(database, proposalId)?.state != ConfederationProposalState.ACCEPTED) return false
        val latest = database.confederationCeremonyDao().getLatestForProposal(proposalId)?.takeIf { it.userPublicKey == userPublicKey }
        return when {
            latest == null -> joinable(database, proposalId, userPublicKey) is Either.Right
            latest.stage == ConfederationCeremonyStage.COMPLETE -> false
            latest.isRunning -> latest.approvedAt == null
            else -> {
                val people = planOf(latest)?.people ?: return false
                val next = ConfederationAttestation.ceremonyId(proposalId, latest.attempt + 1)
                val started = database.confederationCeremonyDao().getCeremonyHeardForSession(next)
                    .any { it.pubKey != userPublicKey && it.pubKey in people }
                started && joinable(database, proposalId, userPublicKey) is Either.Right
            }
        }
    }

    private fun newCeremony(user: HexKey, basis: Basis, plan: Plan, attempt: Int): ConfederationCeremony {
        val groups = plan.seatsOf(user).map { it.group }
        return ConfederationCeremony(
            id = ConfederationAttestation.ceremonyId(plan.proposal.id, attempt),
            proposalId = plan.proposal.id,
            userPublicKey = user,
            basisJson = basis.encode(),
            attempt = attempt,
            attestationRef = plan.attestationRef.toByteArray().toHex(),
            seedContribution = RandomInstance.bytes(32).toHex(),
            // Fresh per role, and persisted: the dealing is a pure function of the seed, which is
            // what lets a device that died before sending it send the same one.
            dealerSeeds = ConfederationRitualEvents.encodeByGroup(groups.associateWith { RandomInstance.bytes(32).toHex() }),
            recoveryNonces = ConfederationRitualEvents.encodeByGroup(groups.associateWith { RandomInstance.bytes(32).toHex() }),
        )
    }

    /** Ends a running ceremony for everybody, as any participant may: the failure is signed, so it takes the key. */
    suspend fun abandon(database: GizaDatabase, sessionId: String, nostrPrivateKey: ByteArray) =
        abandon(database, sessionId, ConfederationActor.local(nostrPrivateKey))

    /** Suspending [ConfederationActor] variant of [abandon]. */
    suspend fun abandon(database: GizaDatabase, sessionId: String, actor: ConfederationActor) {
        val ceremony = database.confederationCeremonyDao().getCeremony(sessionId)?.takeIf { it.isRunning } ?: return
        failOut(database, ceremony, ABANDONED, culprit = null, actor)
    }

    /** Moves every running ceremony [userPublicKey] is in as far as its stored messages allow. */
    suspend fun resumeRunning(database: GizaDatabase, userPublicKey: HexKey, nostrPrivateKey: ByteArray): Int =
        resumeRunning(database, userPublicKey, ConfederationActor.local(nostrPrivateKey))

    /** Suspending [ConfederationActor] variant of [resumeRunning]. */
    suspend fun resumeRunning(database: GizaDatabase, userPublicKey: HexKey, actor: ConfederationActor): Int {
        resumeCompleted(database, userPublicKey)
        val running = database.confederationCeremonyDao().getRunning(userPublicKey)
        running.forEach { ceremony ->
            runCatching { advance(database, ceremony.id, actor) }
                .onFailure { if (it is CancellationException) throw it; logger.e("Could not resume ceremony ${ceremony.id}", it) }
        }
        return running.size
    }

    /** Replays the durable effects of completed ceremonies whose process died after the terminal commit. */
    suspend fun resumeCompleted(database: GizaDatabase, userPublicKey: HexKey) {
        database.confederationCeremonyDao().getCompletedIds(userPublicKey).forEach { id ->
            runCatching {
                val ceremony = database.confederationCeremonyDao().getCeremony(id)
                    ?.takeIf { it.stage == ConfederationCeremonyStage.COMPLETE } ?: return@runCatching
                followThroughCompleted(database, ceremony)
            }.onFailure {
                if (it is CancellationException) throw it
                logger.e("Could not resume completed ceremony $id", it)
            }
        }
    }

    private suspend fun followThroughCompleted(database: GizaDatabase, ceremony: ConfederationCeremony) {
        val plan = planOf(ceremony) ?: return
        val roster = rosterFor(database, ceremony, plan) ?: return
        database.withWriteTransaction {
            announce(database, ceremony, ChatMessage.TYPE_CONFEDERATION_CEREMONY_COMPLETE, "The confederation's key ceremony finished. Its key is made", once = true, at = Clock.System.now())
            checkNotNull(ConfederationFormation.onComplete(database, ceremony, plan, roster)) {
                "The completed ceremony's confederation no longer verifies"
            }
        }
    }

    /**
     * Replays stored heard events for every running ceremony of [userPublicKey] and advances each,
     * outside any Room `@Transaction` so NIP-46 remote signing never holds SQLite write locks.
     */
    suspend fun drainHeard(database: GizaDatabase, userPublicKey: HexKey, actor: ConfederationActor): Int {
        val running = database.confederationCeremonyDao().getRunning(userPublicKey)
        running.forEach { ceremony ->
            runCatching {
                replayStoredMessages(database, ceremony, actor)
                database.confederationCeremonyDao().getCeremony(ceremony.id)?.takeIf { it.isRunning }?.let {
                    advance(database, it.id, actor)
                }
            }.onFailure {
                if (it is CancellationException) throw it
                logger.e("Could not advance ceremony ${ceremony.id} from heard messages", it)
            }
        }
        return running.size
    }

    // ---- inbound ---------------------------------------------------------------------------

    /**
     * Records an envelope heard in [groupRoom] without signing or advancing any ceremony step.
     * Safe to invoke inside a Room `@Transaction` (e.g. `NostrDao.storeNostrEvent`) for remote
     * signers; follow up with [drainHeard] after the transaction releases.
     */
    suspend fun recordFromRoomOnly(
        database: GizaDatabase,
        groupRoom: LocalChatRoom,
        envelope: Event,
        userPublicKey: HexKey,
    ): Boolean {
        if (envelope.kind != ConfederationRitualEvents.CARRIED) return false
        val roomId = groupRoom.chatRoom.id
        if (RoomAdmins.of(database, roomId)?.admins?.contains(userPublicKey) != true) return false
        val proposalId = ConfederationRitualEvents.parseProposalId(envelope.tags) ?: return false
        val events = verifiedEvents(envelope) ?: return false
        ConfederationBridge.heardInRoom(database, roomId, ConfederationBridge.CarryScope.Ceremony(proposalId), events, userPublicKey)
        events.forEach { event -> ConfederationRitualEvents.parseSessionId(event.tags)?.let { hear(database, it, event) } }
        return events.isNotEmpty()
    }

    /**
     * An envelope heard in [groupRoom], a group's own Marmot room (docs/confederation-dkg-inboxes.md,
     * Phase 4): written there by a seated person, or carried in by an admin. What the group's admins owe
     * the other groups' inboxes, and read like any other. A member who is not one of the group's admins
     * has nothing to do with the ceremony, and files nothing.
     */
    suspend fun processFromRoom(
        database: GizaDatabase,
        groupRoom: LocalChatRoom,
        envelope: Event,
        userPublicKey: HexKey,
        nostrPrivateKey: ByteArray,
    ) = processFromRoom(database, groupRoom, envelope, userPublicKey, ConfederationActor.local(nostrPrivateKey))

    /** Suspending [ConfederationActor] variant of [processFromRoom]. */
    suspend fun processFromRoom(
        database: GizaDatabase,
        groupRoom: LocalChatRoom,
        envelope: Event,
        userPublicKey: HexKey,
        actor: ConfederationActor,
    ) {
        if (envelope.kind != ConfederationRitualEvents.CARRIED) return
        val roomId = groupRoom.chatRoom.id
        if (RoomAdmins.of(database, roomId)?.admins?.contains(userPublicKey) != true) return
        val proposalId = ConfederationRitualEvents.parseProposalId(envelope.tags) ?: return
        val events = verifiedEvents(envelope) ?: return
        ConfederationBridge.heardInRoom(database, roomId, ConfederationBridge.CarryScope.Ceremony(proposalId), events, userPublicKey)
        receive(database, events, userPublicKey, actor)
    }

    /**
     * An envelope that came in through [inboxRoomId]'s inbox from another group's admin (Phase 4): it
     * has crossed, so nobody of this group need carry it out. With [nostrPrivateKey] it is acted on at
     * once; without, it is only filed, and replayed when its owner joins or the next message comes.
     */
    suspend fun receiveFromInbox(database: GizaDatabase, inboxRoomId: String, envelope: Event, userPublicKey: HexKey, nostrPrivateKey: ByteArray?) =
        receiveFromInbox(database, inboxRoomId, envelope, userPublicKey, nostrPrivateKey?.let(ConfederationActor::local))

    /** Suspending [ConfederationActor] variant of [receiveFromInbox]. */
    suspend fun receiveFromInbox(database: GizaDatabase, inboxRoomId: String, envelope: Event, userPublicKey: HexKey, actor: ConfederationActor?) {
        val proposalId = ConfederationRitualEvents.parseProposalId(envelope.tags) ?: return
        val events = verifiedEvents(envelope) ?: return
        ConfederationBridge.heardInInbox(database, inboxRoomId, ConfederationBridge.CarryScope.Ceremony(proposalId), events, userPublicKey)
        if (actor == null) {
            events.forEach { event -> ConfederationRitualEvents.parseSessionId(event.tags)?.let { hear(database, it, event) } }
            return
        }
        receive(database, events, userPublicKey, actor)
    }

    /** Queues [events] for [groupRoomId]'s room as one envelope from [userPublicKey]: a carrier's, carrying in. */
    internal suspend fun queueEnvelope(database: GizaDatabase, groupRoomId: String, proposalId: HexKey, userPublicKey: HexKey, events: List<Event>): Boolean {
        val room = database.chatRoomDao().findChatRoomById(groupRoomId)?.takeIf { it.chatRoom.mlsGroupState != null } ?: return false
        writeIntoRoom(database, room, proposalId, userPublicKey, events)
        return true
    }

    /** Each of [events], verified already, filed as heard and read by the ceremony this device's owner has joined, if any. */
    private suspend fun receive(database: GizaDatabase, events: List<Event>, userPublicKey: HexKey, actor: ConfederationActor) {
        events.forEach { event ->
            val sessionId = ConfederationRitualEvents.parseSessionId(event.tags) ?: return@forEach
            hear(database, sessionId, event)
            val ceremony = database.confederationCeremonyDao().getCeremony(sessionId)?.takeIf { it.userPublicKey == userPublicKey }
                ?: return@forEach
            if (!ceremony.isRunning) return@forEach
            if (!record(database, ceremony, event, actor)) return@forEach
            advance(database, ceremony.id, actor)
        }
    }

    /**
     * The events [envelope] carries that this device will read: each signed by its author, of a kind a
     * person signs, naming a session, and about the proposal the envelope names. Null when the envelope
     * names no proposal or carries nothing readable.
     */
    private fun verifiedEvents(envelope: Event): List<Event>? {
        val proposalId = ConfederationRitualEvents.parseProposalId(envelope.tags) ?: run {
            logger.w("Envelope ${envelope.id.take(8)} names no proposal; dropping")
            return null
        }
        val carried = ConfederationRitualEvents.decodeCarried(envelope.content) ?: run {
            logger.w("Envelope ${envelope.id.take(8)} carries nothing readable; dropping")
            return null
        }
        return carried.filter { event ->
            when {
                !event.verify() -> false.also { logger.w("A carried ceremony message ${event.id.take(8)} does not verify as ${event.pubKey.take(8)}'s; dropping") }
                event.kind !in ConfederationRitualEvents.SIGNED -> false
                ConfederationRitualEvents.parseProposalId(event.tags) != proposalId -> false.also {
                    logger.w("Ceremony message ${event.id.take(8)} is about another proposal than its envelope; dropping")
                }
                else -> true
            }
        }
    }

    /**
     * Files [event] as heard for [sessionId], whatever this device makes of it next: what a ceremony
     * joined later is replayed from, by whichever path its messages came
     * (docs/confederation-dkg-inboxes.md, Phase 2). A repeat changes nothing.
     */
    private suspend fun hear(database: GizaDatabase, sessionId: String, event: Event) {
        val proposalId = ConfederationRitualEvents.parseProposalId(event.tags) ?: return
        database.confederationCeremonyDao().getCeremony(sessionId)?.let { ceremony ->
            if (planOf(ceremony)?.people?.contains(event.pubKey) == false) return
        }
        database.confederationCeremonyDao().insertCeremonyHeard(
            ConfederationCeremonyHeard(event.id, proposalId, sessionId, event.kind, event.pubKey, event.toJson())
        )
    }

    /**
     * Files one message. Returns false when it ended the ceremony. Per-person messages are taken
     * only from a person the roster names, carrying a value for exactly the roles they hold; a
     * failure only from someone in the ceremony.
     */
    private suspend fun record(database: GizaDatabase, ceremony: ConfederationCeremony, innerEvent: Event, actor: ConfederationActor): Boolean {
        val plan = planOf(ceremony) ?: return true
        val sender = innerEvent.pubKey

        when (innerEvent.kind) {
            in ConfederationRitualEvents.PER_PERSON -> {
                val groups = plan.seatsOf(sender).map { it.group }.toSet()
                if (groups.isEmpty()) {
                    logger.w("Ceremony ${ceremony.id}: kind ${innerEvent.kind} from ${sender.take(8)}, who holds no role; ignoring")
                    return true
                }
                val keys = when (innerEvent.kind) {
                    ConfederationRitualEvents.HOST_KEYS -> {
                        val hostKeys = ConfederationRitualEvents.HostKeys.decode(innerEvent.content)
                            ?: return malformed(database, ceremony, innerEvent, actor)
                        if (hostKeys.attestation != ceremony.attestationRef) {
                            // D3: somebody built the roster from other statements than this device holds.
                            val differing = plan.acceptanceIds.filter { (group, id) -> hostKeys.statements[group] != id }.keys
                            val named = differing.map { ConfederationManager.nameOf(database, it) }.ifEmpty { listOf("one of the groups") }
                            failOut(
                                database, ceremony,
                                "${ConfederationManager.nameOf(database, sender)} holds a different statement from ${named.joinToString()} than this device does",
                                culprit = null, actor,
                            )
                            return false
                        }
                        hostKeys.keys.keys
                    }
                    ConfederationRitualEvents.DEALINGS -> {
                        val dealings = ConfederationRitualEvents.decodeDealings(innerEvent.content)
                            ?: return malformed(database, ceremony, innerEvent, actor)
                        val sizes = dealingSizes(plan)
                        if (dealings.values.any { it.record.length / 2 != sizes.first || it.ciphertexts.length / 2 != sizes.second }) {
                            return malformed(database, ceremony, innerEvent, actor)
                        }
                        dealings.keys
                    }
                    ConfederationRitualEvents.AUTHORIZATIONS -> ConfederationRitualEvents.Authorizations.decode(innerEvent.content)?.values?.keys
                        ?: return malformed(database, ceremony, innerEvent, actor)
                    else -> ConfederationRitualEvents.decodeAcknowledgments(innerEvent.content)?.keys
                        ?: return malformed(database, ceremony, innerEvent, actor)
                }
                if (keys != groups) {
                    logger.w("Ceremony ${ceremony.id}: kind ${innerEvent.kind} from ${sender.take(8)} is not one value per role; ignoring")
                    return true
                }
                beforeMessageCommitForTest?.invoke()
                val conflict = database.confederationCeremonyDao().insertMessageOrConflict(
                    ConfederationCeremonyMessage(ceremony.id, sender, innerEvent.kind, innerEvent.content)
                )
                if (conflict != null) {
                    failOut(database, ceremony, describeEquivocation(database, ceremony, sender, innerEvent), culprit = sender, actor)
                    return false
                }
            }

            ConfederationRitualEvents.FAILURE -> {
                if (sender !in plan.people) return true
                fail(database, ceremony, "Ended by ${ConfederationManager.nameOf(database, sender)}: ${innerEvent.content}", sender, at = MessageTime.claimed(innerEvent.createdAt))
                return false
            }
        }
        return true
    }

    private suspend fun malformed(
        database: GizaDatabase,
        ceremony: ConfederationCeremony,
        event: Event,
        actor: ConfederationActor,
    ): Boolean {
        val step = when (event.kind) {
            ConfederationRitualEvents.HOST_KEYS -> "host keys"
            ConfederationRitualEvents.DEALINGS -> "dealings"
            ConfederationRitualEvents.AUTHORIZATIONS -> "authorizations"
            else -> "acknowledgments"
        }
        failOut(
            database,
            ceremony,
            "${ConfederationManager.nameOf(database, event.pubKey)} sent malformed $step",
            culprit = event.pubKey,
            actor,
        )
        return false
    }

    // ---- the rounds ----------------------------------------------------------------------------

    /**
     * Takes every step the stored messages now allow, in protocol order, stopping at the first
     * still waiting on somebody. Each step asks whether its output exists, not what the stage
     * says, so re-entering after a crash or a redelivery repeats no work and skips none.
     */
    private suspend fun advance(database: GizaDatabase, sessionId: String, actor: ConfederationActor) {
        // Local inbound processing already holds Room's writer. Taking another advancement
        // mutex there would invert the order against resume/join. Remote ingestion is split
        // out of Room first, so only that path needs serialization against duplicate RPCs.
        if (actor.isLocalSigner) {
            advanceLocked(database, sessionId, actor)
        } else {
            advancing.withLock { advanceLocked(database, sessionId, actor) }
        }
    }

    private suspend fun advanceLocked(database: GizaDatabase, sessionId: String, actor: ConfederationActor) {
        var ceremony = database.confederationCeremonyDao().getCeremony(sessionId) ?: return
        if (!ceremony.isRunning || ceremony.approvedAt == null) return

        val plan = planOf(ceremony) ?: return fail(database, ceremony, "The statements it was built from no longer read", null)
        adminChange(database, plan)?.let { return failOut(database, ceremony, it, null, actor) }
        val me = ceremony.userPublicKey
        val seats = plan.seatsOf(me)
        val host = seats.associate { it.roleId to ConfederationRosterBuilder.hostSecretKey(actor.hostKeySeed, it.group, plan.proposal.id) }

        // 1. This person's host keys, one per role, with their part of the seed and the attestation.
        if (own(database, ceremony, ConfederationRitualEvents.HOST_KEYS) == null) {
            publishOwn(
                database, ceremony, plan, ConfederationRitualEvents.HOST_KEYS,
                ConfederationRitualEvents.HostKeys(
                    keys = seats.associate { it.group to host.getValue(it.roleId).publicKey().value.toHex() },
                    seed = ceremony.seedContribution!!,
                    attestation = ceremony.attestationRef!!,
                    statements = plan.acceptanceIds,
                ).encode(),
                actor,
            )
        }
        val hostMessages = plan.people.associateWith { person ->
            database.confederationCeremonyDao().getMessage(ceremony.id, person, ConfederationRitualEvents.HOST_KEYS)
                ?.let { ConfederationRitualEvents.HostKeys.decode(it.payload) }
                ?: return moveTo(database, ceremony, ConfederationCeremonyStage.COLLECTING_HOST_KEYS)
        }
        val hostKeys = plan.seats.associate { seat -> seat.roleId to PublicKey(ByteVector(hostMessages.getValue(seat.admin).keys.getValue(seat.group))) }
        val roster = when (val built = plan.roster(hostKeys)) {
            is Either.Left -> return failOut(database, ceremony, "The roster cannot be built: ${built.value.message}", null, actor)
            is Either.Right -> built.value
        }
        // D9: everybody's seed, in roster order, after every host key is in and before anybody deals.
        val sessionSeed = ConfederationAttestation.sessionSeed(plan.attestationRef, ceremony.attempt, plan.people.map { hostMessages.getValue(it).seed })

        // 2. This person's dealings. The seeds go once the dealings are stored.
        if (own(database, ceremony, ConfederationRitualEvents.DEALINGS) == null) {
            val seeds = ceremony.dealerSeeds?.let(ConfederationRitualEvents::decodeByGroup)
                ?: return failOut(database, ceremony, "This device lost its dealer seed before dealing", me, actor)
            val dealings = seats.associate { seat ->
                val dealing = ConfederationDkg.participantStep1(roster, seat.roleId, host.getValue(seat.roleId), ByteVector32(seeds.getValue(seat.group)), sessionSeed)
                    .rightOrFail { return failOut(database, ceremony, "Dealing failed: $it", null, actor) }
                seat.group to ConfederationRitualEvents.Dealing(dealing.record.data.toHex(), dealing.ciphertexts.data.toHex())
            }
            publishOwn(database, ceremony, plan, ConfederationRitualEvents.DEALINGS, ConfederationRitualEvents.encodeDealings(dealings), actor)
        }
        if (ceremony.dealerSeeds != null) ceremony = update(database, ceremony) { it.copy(dealerSeeds = null) }

        // 3. The broadcast, computed here from everybody's dealings: it needs no secret (D8).
        val dealings = perRoleDealings(database, ceremony, plan)
            ?: return moveTo(database, ceremony, ConfederationCeremonyStage.DEALING)
        val combined = ConfederationDkg.coordinatorStep1(roster, sessionSeed, dealings)
            .rightOrFail { return failOut(database, ceremony, "Combining the dealings failed: $it", null, actor) }
        combined.fault?.let { return failOut(database, ceremony, describe(database, plan, it), culpritOf(plan, it), actor) }
        val broadcast = ConfederationBroadcast(ByteVector(combined.broadcast!!.toByteArray()))
        val broadcastHash = Crypto.sha256(broadcast.toByteArray()).toHex()
        val ownDealings = ConfederationRitualEvents.decodeDealings(own(database, ceremony, ConfederationRitualEvents.DEALINGS)!!.payload)!!
        val ownRecord = { group: HexKey -> ConfederationDealerRecord(ByteVector(ownDealings.getValue(group).record)) }

        // 4. Each role checks the broadcast, derives the key state itself and authorizes the genesis.
        if (own(database, ceremony, ConfederationRitualEvents.AUTHORIZATIONS) == null) {
            var keyState: ConfederationKeyState? = null
            var transitionHash: ByteVector32? = null
            val authorizations = seats.associate { seat ->
                val step = ConfederationDkg.participantStep2(roster, seat.roleId, host.getValue(seat.roleId), sessionSeed, ownRecord(seat.group), broadcast)
                    .rightOrFail { return failOut(database, ceremony, "Checking the broadcast failed: $it", null, actor) }
                step.fault?.let { return failOut(database, ceremony, describe(database, plan, it), culpritOf(plan, it), actor) }
                keyState = step.keyState
                transitionHash = step.transitionHash
                seat.group to step.authorization!!.toHex()
            }
            ceremony = update(database, ceremony) {
                it.copy(
                    keyState = keyState!!.data.toHex(),
                    transitionHash = transitionHash!!.toHex(),
                    confederationPublicKey = keyState!!.publicKey.value.toHex(),
                )
            }
            publishOwn(
                database, ceremony, plan, ConfederationRitualEvents.AUTHORIZATIONS,
                ConfederationRitualEvents.Authorizations(authorizations, broadcastHash).encode(),
                actor,
            )
        }
        val authorizationMessages = plan.people.associateWith { person ->
            database.confederationCeremonyDao().getMessage(ceremony.id, person, ConfederationRitualEvents.AUTHORIZATIONS)
                ?.let { ConfederationRitualEvents.Authorizations.decode(it.payload) }
                ?: return moveTo(database, ceremony, ConfederationCeremonyStage.AUTHORIZING)
        }
        // Two devices dealt different things computed different broadcasts: say who, before a signature fails on it.
        authorizationMessages.filterValues { it.broadcast != broadcastHash }.keys.takeIf { it.isNotEmpty() }?.let { others ->
            val names = others.map { ConfederationManager.nameOf(database, it) }
            return failOut(database, ceremony, "${names.joinToString()} received different dealings than this device did", null, actor)
        }
        val keyState = ConfederationKeyState.fromData(ByteVector(ceremony.keyState!!), roster)
            .rightOrFail { return failOut(database, ceremony, "This device's key state no longer reads: $it", null, actor) }
        val transitionHash = ByteVector32(ceremony.transitionHash!!)
        val authorizations = plan.seats.associate { seat ->
            seat.roleId to ByteVector64(authorizationMessages.getValue(seat.admin).values.getValue(seat.group))
        }
        val authorizationList = ConfederationDkg.evidenceList(roster, authorizations)
            .rightOrFail { return failOut(database, ceremony, "The authorizations cannot be listed: $it", null, actor) }

        // 5. Each role acknowledges, having stored what its share is recomputed from.
        if (own(database, ceremony, ConfederationRitualEvents.ACKNOWLEDGMENTS) == null) {
            val acknowledgments = seats.associate { seat ->
                val step = ConfederationDkg.participantAcknowledge(roster, seat.roleId, host.getValue(seat.roleId), transitionHash, authorizationList)
                    .rightOrFail { return failOut(database, ceremony, "Acknowledging failed: $it", null, actor) }
                step.fault?.let { return failOut(database, ceremony, describe(database, plan, it), culpritOf(plan, it), actor) }
                seat.group to step.acknowledgment!!.toHex()
            }
            publishOwn(database, ceremony, plan, ConfederationRitualEvents.ACKNOWLEDGMENTS, ConfederationRitualEvents.encodeByGroup(acknowledgments), actor)
        }
        val acknowledgments = perRole(database, ceremony, plan, ConfederationRitualEvents.ACKNOWLEDGMENTS) { ByteVector64(it) }
            ?: return moveTo(database, ceremony, ConfederationCeremonyStage.ACKNOWLEDGING)
        val acknowledgmentList = ConfederationDkg.evidenceList(roster, acknowledgments)
            .rightOrFail { return failOut(database, ceremony, "The acknowledgments cannot be listed: $it", null, actor) }

        // 6. The certified genesis, assembled here: no secret is needed, and nobody can hand one over.
        if (ceremony.genesis == null) {
            val step = ConfederationDkg.coordinatorFinalize(keyState, authorizationList, acknowledgmentList)
                .rightOrFail { return failOut(database, ceremony, "Certifying the genesis failed: $it", null, actor) }
            step.fault?.let { return failOut(database, ceremony, describe(database, plan, it), culpritOf(plan, it), actor) }
            ceremony = update(database, ceremony) { it.copy(genesis = step.genesis!!.data.toHex()) }
        }
        val genesis = ConfederationTransition.fromData(ByteVector(ceremony.genesis!!), null, keyState)
            .rightOrFail { return failOut(database, ceremony, "The genesis does not verify: $it", null, actor) }

        // 7. Each role's share, kept as its recovery package.
        val packages = ceremony.recoveryPackages ?: run {
            adminChange(database, plan)?.let { return failOut(database, ceremony, it, null, actor) }
            val nonces = ConfederationRitualEvents.decodeByGroup(ceremony.recoveryNonces!!)!!
            val made = seats.associate { seat ->
                val result = ConfederationDkg.participantFinalize(
                    genesis, keyState, seat.roleId, host.getValue(seat.roleId), ownRecord(seat.group), broadcast, ByteVector32(nonces.getValue(seat.group)),
                ).rightOrFail { return failOut(database, ceremony, "Finalizing this device's share failed: $it", null, actor) }
                seat.group to result.recovery.data.toHex()
            }
            ConfederationRitualEvents.encodeByGroup(made)
        }
        beforeCompleteCommitForTest?.invoke(ceremony)
        var completed = false
        ceremony = database.withMonotonicStateAdvance(shouldAdvance = { completed }) {
            val current = database.confederationCeremonyDao().getCeremony(ceremony.id) ?: ceremony
            if (!current.isRunning) {
                current
            } else {
                completed = true
                update(database, current) {
                    it.copy(
                        recoveryPackages = packages,
                        dealerSeeds = null,
                        recoveryNonces = null,
                        stage = ConfederationCeremonyStage.COMPLETE,
                    )
                }
            }
        }
        if (!completed) return
        database.scrubFreedPages()
        afterCompletionCommitForTest?.invoke(ceremony)
        followThroughCompleted(database, ceremony)
        logger.i("Ceremony ${ceremony.id} complete: the confederation's key is ${ceremony.confederationPublicKey?.take(12)}")
    }

    // ---- helpers ---------------------------------------------------------------------------

    /** The roster a ceremony ran over, once every host key is in; null before. */
    internal suspend fun rosterFor(database: GizaDatabase, ceremony: ConfederationCeremony, plan: Plan): ConfederationRoster? {
        val hostKeys = plan.seats.associate { seat ->
            val message = database.confederationCeremonyDao().getMessage(ceremony.id, seat.admin, ConfederationRitualEvents.HOST_KEYS)
                ?.let { ConfederationRitualEvents.HostKeys.decode(it.payload) } ?: return null
            seat.roleId to PublicKey(ByteVector(message.keys[seat.group] ?: return null))
        }
        return (plan.roster(hostKeys) as? Either.Right)?.value
    }

    private suspend fun own(database: GizaDatabase, ceremony: ConfederationCeremony, kind: Kind) =
        database.confederationCeremonyDao().getMessage(ceremony.id, ceremony.userPublicKey, kind)

    /** Every role's value from every person's message of [kind], or null while anybody's is missing. */
    private suspend fun <T> perRole(
        database: GizaDatabase,
        ceremony: ConfederationCeremony,
        plan: Plan,
        kind: Kind,
        read: (String) -> T,
    ): Map<ConfederationRoleId, T>? {
        val byPerson = plan.people.associateWith { person ->
            val message = database.confederationCeremonyDao().getMessage(ceremony.id, person, kind) ?: return null
            ConfederationRitualEvents.decodeByGroup(message.payload) ?: return null
        }
        return plan.seats.associate { seat -> seat.roleId to read(byPerson.getValue(seat.admin).getValue(seat.group)) }
    }

    private suspend fun perRoleDealings(database: GizaDatabase, ceremony: ConfederationCeremony, plan: Plan): Map<ConfederationRoleId, ConfederationDkgDealing>? {
        val byPerson = plan.people.associateWith { person ->
            val message = database.confederationCeremonyDao().getMessage(ceremony.id, person, ConfederationRitualEvents.DEALINGS) ?: return null
            ConfederationRitualEvents.decodeDealings(message.payload) ?: return null
        }
        return plan.seats.associate { seat ->
            val d = byPerson.getValue(seat.admin).getValue(seat.group)
            seat.roleId to ConfederationDkgDealing(ConfederationDealerRecord(ByteVector(d.record)), ConfederationCiphertexts(ByteVector(d.ciphertexts)))
        }
    }

    /**
     * Two different messages of one step from one person, both signed by them: said as who, which
     * step, and the two event ids, which anyone holding them can check (docs/confederation-dkg-inboxes.md,
     * Phase 3). A NIP-17 seal could be denied; a signed event cannot.
     */
    private suspend fun describeEquivocation(database: GizaDatabase, ceremony: ConfederationCeremony, sender: HexKey, second: Event): String {
        val first = database.confederationCeremonyDao().getCeremonyHeardForSession(ceremony.id)
            .firstOrNull { it.pubKey == sender && it.kind == second.kind && it.id != second.id }?.id
        val step = when (second.kind) {
            ConfederationRitualEvents.HOST_KEYS -> "host keys"
            ConfederationRitualEvents.DEALINGS -> "dealings"
            ConfederationRitualEvents.AUTHORIZATIONS -> "authorizations"
            else -> "acknowledgments"
        }
        val ids = listOfNotNull(first, second.id).joinToString(" and ") { it.take(12) }
        return "${ConfederationManager.nameOf(database, sender)} sent two different $step, both signed ($ids)"
    }

    private fun culpritOf(plan: Plan, fault: ConfederationFault): HexKey? = fault.role?.let { plan.seatOf(it)?.admin }

    /**
     * A fault said as who and what, for the failure line and the decline everybody sees. There is
     * no coordinator to blame: what upstream calls the coordinator is this device, computing the
     * broadcast from the dealings it was sent.
     */
    private suspend fun describe(database: GizaDatabase, plan: Plan, fault: ConfederationFault): String {
        val who = fault.role?.let(plan::seatOf)?.let { seat ->
            "${ConfederationManager.nameOf(database, seat.admin)} for ${ConfederationManager.nameOf(database, seat.group)}"
        }
        return when (fault.kind) {
            ConfederationFault.Kind.COORDINATOR -> "The dealings this device was sent do not combine; a participant sent something no honest participant sends"
            ConfederationFault.Kind.ROLE -> "${who ?: "A participant"} sent something no honest participant sends"
            ConfederationFault.Kind.ROLE_OR_COORDINATOR -> "A share dealt by ${who ?: "a participant"} did not decrypt here"
            ConfederationFault.Kind.UNKNOWN -> "A message from ${who ?: "a participant"} does not verify"
            ConfederationFault.Kind.INVALID_CONFIGURATION -> "The roster and keys make no valid key; nobody is at fault"
        }
    }

    private inline fun <T> Either<Throwable, T>.rightOrFail(onLeft: (String) -> Nothing): T = when (this) {
        is Either.Right -> value
        is Either.Left -> onLeft(value.message ?: value.toString())
    }

    private suspend fun update(
        database: GizaDatabase,
        ceremony: ConfederationCeremony,
        transform: (ConfederationCeremony) -> ConfederationCeremony,
    ): ConfederationCeremony {
        val current = database.confederationCeremonyDao().getCeremony(ceremony.id) ?: ceremony
        val next = transform(current).copy(updatedAt = Clock.System.now())
        database.confederationCeremonyDao().upsert(next)
        return next
    }

    private suspend fun moveTo(database: GizaDatabase, ceremony: ConfederationCeremony, stage: ConfederationCeremonyStage) {
        if (ceremony.stage == stage) return
        update(database, ceremony) { current ->
            if (!current.isRunning || current.stage.ordinal >= stage.ordinal) current else current.copy(stage = stage)
        }
    }

    /** Signs first, then durably ends the ceremony and queues its failure in one transaction. */
    private suspend fun failOut(database: GizaDatabase, ceremony: ConfederationCeremony, reason: String, culprit: HexKey?, actor: ConfederationActor) {
        val signed = sign(ceremony, ConfederationRitualEvents.FAILURE, reason, actor)
        failOnce(database, ceremony, reason, culprit, signed)
    }

    private suspend fun fail(
        database: GizaDatabase,
        ceremony: ConfederationCeremony,
        reason: String,
        culprit: HexKey?,
        at: Instant = Clock.System.now(),
    ) {
        failOnce(database, ceremony, reason, culprit, signedFailure = null, at = at)
    }

    private suspend fun failOnce(
        database: GizaDatabase,
        ceremony: ConfederationCeremony,
        reason: String,
        culprit: HexKey?,
        signedFailure: Event?,
        at: Instant = Clock.System.now(),
    ) {
        val failed = database.withMonotonicStateAdvance(shouldAdvance = { it }) {
            val current = database.confederationCeremonyDao().getCeremony(ceremony.id) ?: ceremony
            if (!current.isRunning) return@withMonotonicStateAdvance false
            val next = update(database, current) {
                it.copy(
                    stage = ConfederationCeremonyStage.FAILED,
                    failureReason = reason,
                    culprit = culprit,
                    dealerSeeds = null,
                    recoveryNonces = null,
                )
            }
            signedFailure?.let { persistBroadcast(database, next, planOf(next), it) }
            afterFailurePersistForTest?.invoke()
            announce(database, next, ChatMessage.TYPE_CONFEDERATION_CEREMONY_FAILED, "The confederation's key ceremony ended: $reason", at = at)
            true
        }
        if (!failed) return
        database.scrubFreedPages()
        logger.w("Ceremony ${ceremony.id} failed: $reason")
    }

    private suspend fun publishOwn(database: GizaDatabase, ceremony: ConfederationCeremony, plan: Plan, kind: Kind, content: String, actor: ConfederationActor) {
        broadcast(database, ceremony, plan, kind, content, actor)
        database.confederationCeremonyDao().insertMessage(ConfederationCeremonyMessage(ceremony.id, ceremony.userPublicKey, kind, content))
    }

    private suspend fun sign(
        ceremony: ConfederationCeremony,
        kind: Kind,
        content: String,
        actor: ConfederationActor,
    ): Event {
        val ceremonyTags = arrayOf(
            ConfederationRitualEvents.sessionTag(ceremony.id),
            arrayOf(ConfederationRitualEvents.PROPOSAL_TAG, ceremony.proposalId),
            arrayOf(ConfederationRitualEvents.ATTEMPT_TAG, ceremony.attempt.toString()),
        )
        val signed = actor.signer.sign<Event>(Clock.System.now().epochSeconds, kind, ceremonyTags, content)
        check(signed.pubKey == ceremony.userPublicKey) { "A ceremony message has to be signed by the person whose ceremony it is" }
        return signed
    }

    /** Writes a signed message, its room envelopes, and their carry obligations. */
    private suspend fun persistBroadcast(database: GizaDatabase, ceremony: ConfederationCeremony, plan: Plan?, signed: Event) {
        hear(database, ceremony.id, signed)
        val rooms = plan?.let { roomsFor(database, it, ceremony.userPublicKey) }.orEmpty()
        if (rooms.isEmpty()) logger.w("Ceremony message kind ${signed.kind} for ${ceremony.id.take(8)}: this device holds none of its owner's groups' rooms, so it goes nowhere")
        rooms.forEach { room ->
            writeIntoRoom(database, room, ceremony.proposalId, ceremony.userPublicKey, listOf(signed))
            ConfederationBridge.heardInRoom(database, room.chatRoom.id, ConfederationBridge.CarryScope.Ceremony(ceremony.proposalId), listOf(signed), ceremony.userPublicKey)
        }
    }

    /** Signs one message as this device's owner and writes it, carried. */
    private suspend fun broadcast(
        database: GizaDatabase,
        ceremony: ConfederationCeremony,
        plan: Plan?,
        kind: Kind,
        content: String,
        actor: ConfederationActor,
    ) {
        persistBroadcast(database, ceremony, plan, sign(ceremony, kind, content, actor))
    }

    /** Queues an envelope of [events] for a group's Marmot [room], encrypted to the room as a group event. */
    private suspend fun writeIntoRoom(database: GizaDatabase, room: LocalChatRoom, proposalId: HexKey, userPublicKey: HexKey, events: List<Event>) {
        // Names the room, so the same events written into two rooms -- by someone seated in two
        // groups -- are two envelopes rather than one row overwriting the other.
        val tags = arrayOf(arrayOf(ConfederationRitualEvents.PROPOSAL_TAG, proposalId), arrayOf(ConfederationSigningEvents.ROOM_TAG, room.chatRoom.id))
        val content = ConfederationRitualEvents.encodeCarried(events)
        val createdAt = Clock.System.now().epochSeconds
        val id = EventHasher.hashId(userPublicKey, createdAt, ConfederationRitualEvents.CARRIED, tags, content)
        database.marmotInnerEventDao().upsert(
            MarmotInnerEvent(
                id = id,
                publicKey = userPublicKey,
                kind = ConfederationRitualEvents.CARRIED,
                createdAt = Instant.fromEpochSeconds(createdAt),
                tags = tags,
                content = content,
                chatRoomId = room.chatRoom.id,
            )
        )
    }

    /**
     * Feeds in what arrived before this device's owner joined: what was heard, by any path, verified
     * again (docs/confederation-dkg-inboxes.md, Phase 2).
     */
    private suspend fun replayStoredMessages(database: GizaDatabase, ceremony: ConfederationCeremony, actor: ConfederationActor) {
        val plan = planOf(ceremony) ?: return
        database.confederationCeremonyDao().deleteCeremonyHeardOutsideRoster(ceremony.proposalId, plan.people.toList())
        database.confederationCeremonyDao().getCeremonyHeardForSession(ceremony.id)
            .mapNotNull { Event.fromJsonOrNull(it.eventJson) }
            .distinctBy { it.id }
            .filter { it.pubKey != ceremony.userPublicKey && it.kind in ConfederationRitualEvents.SIGNED && it.verify() }
            .sortedBy { it.createdAt }
            .forEach { event ->
                if (!record(database, database.confederationCeremonyDao().getCeremony(ceremony.id) ?: return, event, actor)) return
            }
    }

    /**
     * A line about [ceremony] in the room of every group its person holds a seat in, written by this
     * device for itself and sent nowhere (docs/confederation-dkg-inboxes.md): where an admin looks, now
     * that the ceremony has no room. It carries the proposal's id, which is what the line opens.
     */
    private suspend fun announce(
        database: GizaDatabase,
        ceremony: ConfederationCeremony,
        type: String,
        content: String,
        once: Boolean = false,
        // A seat's FAILURE is dated by its message; what this device did or concluded, now
        // (docs/message-timestamps.md, Phase 2).
        at: Instant,
    ) {
        val plan = planOf(ceremony) ?: return
        roomsFor(database, plan, ceremony.userPublicKey).forEach { room ->
            if (once && database.chatMessageDao().countSessionRoomLines(room.chatRoom.id, ceremony.proposalId, type) > 0) return@forEach
            database.chatMessageDao().upsert(
                ChatMessage(
                    // The proposal, so the line opens its ceremony. Not a FROST session: the column has
                    // no key onto one, and the transcript reads it by the line's type.
                    frostSigningSessionId = ceremony.proposalId,
                    senderPublicKey = ceremony.userPublicKey,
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
}
