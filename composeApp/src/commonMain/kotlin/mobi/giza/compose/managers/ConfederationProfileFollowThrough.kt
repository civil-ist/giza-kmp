package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ConfederationSigningAttempt
import mobi.giza.compose.database.model.ConfederationSigningStage
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.confederation.ConfederationProfileChangeState

/**
 * From a change its groups endorsed to the confederation's signature on it, with nobody asked
 * (docs/confederation-profile.md, D6).
 *
 * Once a role holder's device holds vouchers from `T` groups for a change, somebody has to start the
 * signing. Nobody is in charge, so an order says who: the roster's people sorted bytewise, the first
 * at once, the `k`-th once `k` [WAIT_PER_PLACE]s have passed since the `T`-th voucher reached their
 * device with no attempt for it heard. A failed attempt -- a nonce lost to a restart, a selected
 * device gone quiet -- is started again by the same rule, after a delay that doubles from
 * [WAIT_PER_PLACE] up to [MAX_BACKOFF], until the change expires.
 */
object ConfederationProfileFollowThrough {
    private val logger = Logger.withTag("ConfederationProfileFollowThrough")
    private val mutex = Mutex()

    val WAIT_PER_PLACE: Duration = 10.minutes
    val MAX_BACKOFF: Duration = 2.hours
    private val LOOK_AGAIN: Duration = 1.minutes

    /** Looks at every change this device holds, every [LOOK_AGAIN], for as long as it runs. */
    suspend fun observe(database: GizaDatabase, keyPair: KeyPair) {
        val secret = keyPair.privKey ?: return
        val me = keyPair.pubKey.toHexKey()
        while (true) {
            runCatching { sweep(database, me, secret) }.onFailure {
                if (it is CancellationException) throw it
                logger.e("Could not follow profile changes through", it)
            }
            delay(LOOK_AGAIN)
        }
    }

    /** One look at every change this device holds. Returns the attempts it started. */
    suspend fun sweep(database: GizaDatabase, userPublicKey: HexKey, nostrPrivateKey: ByteArray, now: Instant = Clock.System.now()): List<ConfederationSigningAttempt> =
        database.confederationDao().getProfileChanges().mapNotNull { row ->
            runCatching { takeNextStep(database, row.id, userPublicKey, nostrPrivateKey, now) }
                .onFailure { if (it is CancellationException) throw it; logger.e("Could not follow ${row.id.take(8)} through", it) }
                .getOrNull()
        }

    /**
     * Starts the confederation's signing of [changeId]'s kind:0 if it is [userPublicKey]'s turn, and
     * returns the attempt it started; null when there is nothing to do here yet.
     */
    suspend fun takeNextStep(
        database: GizaDatabase,
        changeId: HexKey,
        userPublicKey: HexKey,
        nostrPrivateKey: ByteArray,
        now: Instant = Clock.System.now(),
    ): ConfederationSigningAttempt? = mutex.withLock {
        val change = ConfederationProfileManager.change(database, changeId) ?: return@withLock null
        val held = ConfederationSigningManager.held(database, change.confederation) ?: return@withLock null
        val place = held.plan.people.sorted().indexOf(userPublicKey).takeIf { it >= 0 } ?: return@withLock null
        val room = database.chatRoomDao().findChatRoomById(held.confederation.id) ?: return@withLock null
        val status = ConfederationProfileManager.status(database, changeId, now.epochSeconds) ?: return@withLock null
        if (status.state != ConfederationProfileChangeState.ENDORSED) return@withLock null

        val vouchers = ConfederationSigningManager.vouchersFor(database, held, change.profileId, now.epochSeconds)
        if (vouchers.size < held.plan.proposal.threshold) return@withLock null

        val attempts = database.confederationCeremonyDao().getAttempts(held.confederation.id, userPublicKey)
            .filter { runCatching { Event.fromJson(it.eventJson).id }.getOrNull() == change.profileId }
        if (attempts.any { it.isRunning || it.stage == ConfederationSigningStage.COMPLETE }) return@withLock null

        val failures = attempts.filter { it.stage == ConfederationSigningStage.FAILED }
        val since = if (failures.isEmpty()) {
            arrivalOfThreshold(database, change.confederation, vouchers.map { it.id }.toSet(), held.plan.proposal.threshold) ?: return@withLock null
        } else {
            failures.maxOf { it.updatedAt } + backoff(failures.size)
        }
        if (now < since + WAIT_PER_PLACE * place) return@withLock null

        logger.i("Starting the confederation's signing of change ${changeId.take(8)}, place $place, after ${failures.size} failed attempt(s)")
        ConfederationSigningManager.propose(
            database, room, userPublicKey, change.profile.kind, change.profile.tags, change.profile.content, nostrPrivateKey,
            createdAt = change.profile.createdAt, vouchers = vouchers,
        )
    }

    /** How long after the [failures]-th failure the next attempt waits, before each place's own wait. */
    fun backoff(failures: Int): Duration {
        var wait = WAIT_PER_PLACE
        repeat((failures - 1).coerceAtLeast(0)) { wait = (wait * 2).coerceAtMost(MAX_BACKOFF) }
        return wait
    }

    /** When the [threshold]-th of [voucherIds] reached this device: the moment the change could be signed. */
    private suspend fun arrivalOfThreshold(database: GizaDatabase, confederationId: HexKey, voucherIds: Set<HexKey>, threshold: Int): Instant? =
        database.confederationDao().getEventsForConfederation(confederationId)
            .filter { it.kind == ConfederationKinds.VOUCHER && it.id in voucherIds }
            .map { it.receivedAt }
            .sorted()
            .getOrNull(threshold - 1)
}
