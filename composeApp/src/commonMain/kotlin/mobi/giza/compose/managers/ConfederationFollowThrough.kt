package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.delay
import kotlin.time.Instant
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration
import kotlin.time.Clock
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.Confederation
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.nostr.confederation.ConfederationRosterBuilder
import mobi.giza.compose.repository.ChatRepository

/**
 * The confederation's room, made once the key exists by the device of the first of its people, or
 * after a wait the next (docs/confederation.md, Phase 13, and
 * docs/confederation-without-coordinator.md, D11), in the shape of `CeremonyFollowThrough`.
 *
 * The room is an ordinary keyed Marmot room: its id is derived from the confederation's key the way
 * every keyed room's is (D10), its routing address is random, and every role holder is a member and
 * an admin. It is born governed, so every later change to who is in it needs the confederation's
 * signature -- which, until Part C, nothing can make. Its founding members are therefore its
 * members, and the room says so.
 */
object ConfederationFollowThrough {
    private val logger = Logger.withTag("ConfederationFollowThrough")
    private val mutex = Mutex()

    /** How long each place in the order waits for the room before making it itself (D11). */
    val WAIT_PER_PLACE: Duration = 1.hours

    /** How often the follow-through looks again with nothing else changing: a wait running out is not an event. */
    private val LOOK_AGAIN: Duration = 10.minutes

    /**
     * Follows every confederation this device holds, until cancelled. A key package arriving looks
     * again, and so does the passing of time, which is what lets the next in the order step in.
     */
    suspend fun observe(database: GizaDatabase, chatRepository: ChatRepository, keyPair: KeyPair) {
        combine(
            database.confederationCeremonyDao().observeConfederations(),
            database.marmotKeyPackageDao().observeCount(),
            flow { while (true) { emit(Unit); delay(LOOK_AGAIN) } },
        ) { confederations, _, _ -> confederations }
            .conflate()
            .collect { confederations ->
                confederations.forEach { confederation ->
                    try {
                        takeNextStep(database, chatRepository, confederation, keyPair)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        logger.e("Following confederation ${confederation.id.take(12)} through failed", e)
                    }
                }
            }
    }

    /**
     * Makes [confederation]'s room if it is this device's owner's turn and the room is not here yet
     * (docs/confederation-without-coordinator.md, D11). Nobody coordinated the ceremony, so an order
     * says who: the roster's people sorted bytewise, the first at once, and the `k`-th once
     * `k` [WAIT_PER_PLACE]s have passed since the confederation formed on this device with no
     * welcome to its room. One person away delays the room by an hour, not for good.
     */
    suspend fun takeNextStep(
        database: GizaDatabase,
        chatRepository: ChatRepository,
        confederation: Confederation,
        keyPair: KeyPair,
        keyPackageLookupTimeout: Long = MarmotGroupCreation.KEY_PACKAGE_LOOKUP_TIMEOUT,
        now: Instant = Clock.System.now(),
    ): MarmotGroupCreation.Outcome? = mutex.withLock {
        if (database.chatRoomDao().findChatRoomById(confederation.id) != null) return@withLock null
        val ceremony = database.confederationCeremonyDao().getCeremony(confederation.ceremonyId) ?: return@withLock null
        val plan = ConfederationRitualManager.planOf(ceremony) ?: return@withLock null
        val place = placeOf(plan, keyPair.pubKey.toHexKey()) ?: return@withLock null
        if (now < confederation.createdAt + WAIT_PER_PLACE * place) return@withLock null
        createRoom(database, chatRepository, confederation, keyPair, keyPackageLookupTimeout)
    }

    /** Who makes the room for [plan]'s confederation first: the first of its people, sorted bytewise (D11). */
    fun creatorOf(plan: ConfederationRosterBuilder.Plan): HexKey = plan.people.min()

    /** [person]'s place in the order of who makes the room, from 0; null for someone with no role. */
    fun placeOf(plan: ConfederationRosterBuilder.Plan, person: HexKey): Int? =
        plan.people.sorted().indexOf(person).takeIf { it >= 0 }

    /**
     * Whether a welcome to [roomId] from [sender] should replace the room this device holds there
     * (D11, and docs/confederation-without-coordinator.md, Phase 0, check 6). Two people who both
     * made the confederation's room made two MLS groups under one id, and each device would keep
     * whichever welcome reached it first. So for a confederation's room, a welcome from someone
     * earlier in the order than whoever made the group this device holds wins, on every device,
     * whatever order the welcomes came in. Never for any other room.
     */
    suspend fun welcomeReplaces(database: GizaDatabase, roomId: HexKey, sender: HexKey): Boolean {
        val confederation = database.confederationCeremonyDao().getConfederation(roomId) ?: return false
        val current = confederation.roomCreator ?: return false
        val ceremony = database.confederationCeremonyDao().getCeremony(confederation.ceremonyId) ?: return false
        val plan = ConfederationRitualManager.planOf(ceremony) ?: return false
        if (sender !in plan.people) return false
        return sender < current
    }

    /** Notes that this device now holds [creator]'s MLS group as [roomId], if it is a confederation's room. */
    suspend fun heldUnder(database: GizaDatabase, roomId: HexKey, creator: HexKey) {
        val confederation = database.confederationCeremonyDao().getConfederation(roomId) ?: return
        database.confederationCeremonyDao().upsertConfederation(confederation.copy(roomCreator = creator))
    }

    /**
     * Creates [confederation]'s room. Any role holder may -- [creatorOf]'s device does it on its
     * own -- and anybody else is refused: listing themselves as the creator would put a member into
     * a room the confederation never chose.
     */
    suspend fun createRoom(
        database: GizaDatabase,
        chatRepository: ChatRepository,
        confederation: Confederation,
        keyPair: KeyPair,
        keyPackageLookupTimeout: Long = MarmotGroupCreation.KEY_PACKAGE_LOOKUP_TIMEOUT,
    ): MarmotGroupCreation.Outcome {
        if (!ConfederationFormation.verifies(confederation)) {
            return MarmotGroupCreation.Outcome.Failed("This confederation's record does not verify.")
        }
        val ceremony = database.confederationCeremonyDao().getCeremony(confederation.ceremonyId)
            ?: return MarmotGroupCreation.Outcome.Failed("This device holds no ceremony for this confederation.")
        val plan = ConfederationRitualManager.planOf(ceremony)
            ?: return MarmotGroupCreation.Outcome.Failed("This confederation's roster no longer reads.")
        val me = keyPair.pubKey.toHexKey()
        if (me !in plan.people) {
            return MarmotGroupCreation.Outcome.Failed("Only someone who holds a role in the confederation can create its room.")
        }

        val outcome = MarmotGroupCreation.create(
            database = database,
            chatRepository = chatRepository,
            groupId = confederation.id,
            name = confederation.name,
            purpose = "A confederation of ${plan.groups.size} groups, whose key their admins hold together.",
            adminPublicKeys = plan.people.toSet(),
            minimumAdmins = Quorum.minimumAdmins(plan.proposal.threshold),
            userPublicKey = me,
            keyPair = keyPair,
            keyPackageLookupTimeout = keyPackageLookupTimeout,
        )
        if (outcome is MarmotGroupCreation.Outcome.Created) heldUnder(database, confederation.id, me)
        when (outcome) {
            is MarmotGroupCreation.Outcome.Created -> logger.i("Created confederation room ${confederation.id.take(12)}; not added: ${outcome.notAdded.size}")
            is MarmotGroupCreation.Outcome.BlockedOn -> logger.i("Confederation room ${confederation.id.take(12)} waits on ${outcome.missing.size} key package(s)")
            is MarmotGroupCreation.Outcome.Failed -> logger.w("Confederation room ${confederation.id.take(12)}: ${outcome.reason}")
            is MarmotGroupCreation.Outcome.Existing -> Unit
        }
        return outcome
    }
}
