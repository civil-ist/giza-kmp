package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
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
import mobi.giza.compose.nostr.confederation.ConfederationChangeState

/**
 * From a proposal its groups endorsed -- a profile, a post, the charter -- to the confederation's
 * signature on it, with nobody asked (docs/confederation-profile.md, D6; docs/confederation-proposals.md).
 *
 * Once a role holder's device holds vouchers from `T` groups for a proposal, somebody has to start the
 * signing. Nobody is in charge, so an order says who: the roster's people sorted bytewise, the first
 * at once, the `k`-th once `k` [WAIT_PER_PLACE]s have passed since the `T`-th voucher reached their
 * device with no attempt for it heard. A failed attempt -- a nonce lost to a restart, a selected
 * device gone quiet -- is started again by the same rule, after a delay that doubles from
 * [WAIT_PER_PLACE] up to [MAX_BACKOFF], until the proposal expires.
 */
object ConfederationChangeFollowThrough {
    private val logger = Logger.withTag("ConfederationChangeFollowThrough")
    private val mutex = Mutex()

    val WAIT_PER_PLACE: Duration = 10.minutes
    val MAX_BACKOFF: Duration = 2.hours
    private val LOOK_AGAIN: Duration = 1.minutes

    /** Looks at every change this device holds, every [LOOK_AGAIN], for as long as it runs. */
    suspend fun observe(database: GizaDatabase, keyPair: KeyPair, actor: ConfederationActor? = null) {
        val activeActor = actor ?: keyPair.privKey?.let(ConfederationActor::local) ?: return
        val me = keyPair.pubKey.toHexKey()
        while (true) {
            runCatching { sweep(database, me, activeActor) }.onFailure {
                if (it is CancellationException) throw it
                logger.e("Could not follow proposals through", it)
            }
            delay(LOOK_AGAIN)
        }
    }

    /** One look at every change this device holds. Returns the attempts it started. */
    suspend fun sweep(database: GizaDatabase, userPublicKey: HexKey, nostrPrivateKey: ByteArray, now: Instant = Clock.System.now()): List<ConfederationSigningAttempt> =
        sweep(database, userPublicKey, ConfederationActor.local(nostrPrivateKey), now)

    /** Suspending [ConfederationActor] variant supporting both local keys and NIP-46 remote signers. */
    suspend fun sweep(database: GizaDatabase, userPublicKey: HexKey, actor: ConfederationActor, now: Instant = Clock.System.now()): List<ConfederationSigningAttempt> =
        database.confederationDao().getChanges().mapNotNull { row ->
            runCatching { takeNextStep(database, row.id, userPublicKey, actor, now) }
                .onFailure { if (it is CancellationException) throw it; logger.e("Could not follow ${row.id.take(8)} through", it) }
                .getOrNull()
        }

    /**
     * Starts the confederation's signing of [changeId]'s event if it is [userPublicKey]'s turn, and
     * returns the attempt it started; null when there is nothing to do here yet.
     */
    suspend fun takeNextStep(
        database: GizaDatabase,
        changeId: HexKey,
        userPublicKey: HexKey,
        nostrPrivateKey: ByteArray,
        now: Instant = Clock.System.now(),
    ): ConfederationSigningAttempt? = takeNextStep(database, changeId, userPublicKey, ConfederationActor.local(nostrPrivateKey), now)

    /** Suspending [ConfederationActor] variant of [takeNextStep]. */
    suspend fun takeNextStep(
        database: GizaDatabase,
        changeId: HexKey,
        userPublicKey: HexKey,
        actor: ConfederationActor,
        now: Instant = Clock.System.now(),
    ): ConfederationSigningAttempt? = mutex.withLock {
        val change = ConfederationProfileManager.change(database, changeId) ?: return@withLock null
        val held = ConfederationSigningManager.held(database, change.confederation) ?: return@withLock null
        val place = held.plan.people.sorted().indexOf(userPublicKey).takeIf { it >= 0 } ?: return@withLock null
        val status = ConfederationProfileManager.status(database, changeId, now.epochSeconds) ?: return@withLock null
        if (status.state != ConfederationChangeState.ENDORSED) return@withLock null

        val vouchers = ConfederationSigningManager.vouchersFor(database, held, change, now.epochSeconds)
        if (vouchers.size < held.plan.proposal.threshold) return@withLock null

        // Reopen any valid out-of-order proposal that arrived before this change's endorsement state
        // so we join it rather than starting a duplicate crossed attempt.
        ConfederationSigningManager.reopenDeferredProposals(database, held.confederation.id, userPublicKey, actor)

        // Only count accepted attempts bound to this exact changeId and valid event hash so a rogue
        // role holder's ingress-refused proposal (fake/withdrawn change tag, missing vouchers, or
        // corrupted event) can neither suppress nor apply exponential backoff to this change.
        val attempts = database.confederationCeremonyDao().getAttempts(held.confederation.id, userPublicKey)
            .filter { attempt ->
                val event = Event.fromJsonOrNull(attempt.eventJson) ?: return@filter false
                event.id == change.eventId &&
                    EventHasher.hashId(event.pubKey, event.createdAt, event.kind, event.tags, event.content) == change.eventId &&
                    ConfederationSigningManager.acceptedChangeId(database, attempt) == change.id
            }
        attempts.filter { it.isRunning }.forEach { attempt ->
            ConfederationSigningManager.expireIfStalled(database, attempt, actor, now)
        }
        val currentAttempts = attempts.map { attempt ->
            database.confederationCeremonyDao().getAttempt(attempt.confederationId, attempt.id) ?: attempt
        }
        if (currentAttempts.any { it.isRunning || it.stage == ConfederationSigningStage.COMPLETE }) return@withLock null

        val failures = currentAttempts.filter { it.stage == ConfederationSigningStage.FAILED }
        val since = if (failures.isEmpty()) {
            arrivalOfThreshold(database, change.confederation, vouchers.map { it.id }.toSet(), held.plan.proposal.threshold) ?: return@withLock null
        } else {
            failures.maxOf { it.updatedAt } + backoff(failures.size)
        }
        if (now < since + WAIT_PER_PLACE * place) return@withLock null

        logger.i("Starting the confederation's signing of change ${changeId.take(8)}, place $place, after ${failures.size} failed attempt(s)")
        ConfederationSigningManager.propose(
            database, held.confederation.id, userPublicKey, change.event.kind, change.event.tags, change.event.content, actor,
            createdAt = change.event.createdAt, vouchers = vouchers, changeId = change.id,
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
