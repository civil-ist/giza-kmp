package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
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
 * The confederation's room, made once the key exists by the device of the first of its people
 * (docs/confederation.md, Phase 13, and docs/confederation-without-coordinator.md, D11), in the
 * shape of `CeremonyFollowThrough`.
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

    /** Follows every confederation this device holds, until cancelled. A key package arriving looks again. */
    suspend fun observe(database: GizaDatabase, chatRepository: ChatRepository, keyPair: KeyPair) {
        combine(
            database.confederationCeremonyDao().observeConfederations(),
            database.marmotKeyPackageDao().observeCount(),
        ) { confederations, _ -> confederations }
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
     * Makes [confederation]'s room if this device's owner is the one who makes it and the room is
     * not here yet: the first of the roster's people, sorted bytewise
     * (docs/confederation-without-coordinator.md, D11). Nobody coordinated the ceremony, so the
     * order is the only thing that can say who.
     */
    suspend fun takeNextStep(
        database: GizaDatabase,
        chatRepository: ChatRepository,
        confederation: Confederation,
        keyPair: KeyPair,
        keyPackageLookupTimeout: Long = MarmotGroupCreation.KEY_PACKAGE_LOOKUP_TIMEOUT,
    ): MarmotGroupCreation.Outcome? = mutex.withLock {
        if (database.chatRoomDao().findChatRoomById(confederation.id) != null) return@withLock null
        val ceremony = database.confederationCeremonyDao().getCeremony(confederation.ceremonyId) ?: return@withLock null
        val plan = ConfederationRitualManager.planOf(ceremony) ?: return@withLock null
        if (creatorOf(plan) != keyPair.pubKey.toHexKey()) return@withLock null
        createRoom(database, chatRepository, confederation, keyPair, keyPackageLookupTimeout)
    }

    /** Who makes the room for [plan]'s confederation: the first of its people, sorted bytewise (D11). */
    fun creatorOf(plan: ConfederationRosterBuilder.Plan): HexKey = plan.people.min()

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
        when (outcome) {
            is MarmotGroupCreation.Outcome.Created -> logger.i("Created confederation room ${confederation.id.take(12)}; not added: ${outcome.notAdded.size}")
            is MarmotGroupCreation.Outcome.BlockedOn -> logger.i("Confederation room ${confederation.id.take(12)} waits on ${outcome.missing.size} key package(s)")
            is MarmotGroupCreation.Outcome.Failed -> logger.w("Confederation room ${confederation.id.take(12)}: ${outcome.reason}")
            is MarmotGroupCreation.Outcome.Existing -> Unit
        }
        return outcome
    }
}
