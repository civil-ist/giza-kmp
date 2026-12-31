package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import com.vitorpamplona.marmot.appComponents.AccountDevicesV1
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageFetcher
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip01Core.signers.SignerExceptions
import com.vitorpamplona.quartz.nip51Lists.encryption.PrivateTagsInContent
import com.vitorpamplona.quartz.nip65RelayList.AdvertisedRelayListEvent
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.toKeyPair
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.nostr.SignInSync
import mobi.giza.compose.repository.MarmotRepository

internal fun Event.matchesSigningRequest(
    requestedPublicKey: String,
    requestedCreatedAt: Long,
    requestedKind: Int,
    requestedTags: Array<Array<String>>,
    requestedContent: String,
): Boolean = pubKey == requestedPublicKey &&
    createdAt == requestedCreatedAt &&
    kind == requestedKind &&
    tags.contentDeepEquals(requestedTags) &&
    content == requestedContent

class NotaryEngine(
    val activeIdentityStateFlow: StateFlow<Identity?>,
    val nostrRepository: mobi.giza.compose.repository.NostrRepository,
    val chatRepository: mobi.giza.compose.repository.ChatRepository,
    val marmotRepository: MarmotRepository,
    val scope: CoroutineScope,
    private val initialRetryBackoff: Duration = 5.seconds,
    private val maxRetryBackoff: Duration = 60.seconds,
    private val maxTransientRetries: Int = 5,
    private val initialKeyPackageDelay: Duration = 3.seconds,
    private val elapsedMillis: () -> Long = defaultElapsedMillis(),
) {

    companion object {
        private const val TAG = "NotaryEngine"

        /**
         * Whether a package advertises all of [required]. A package from before `0x8011` falls short
         * for an account whose leaves now carry it, so the notary publishes its replacement
         * (docs/post-quantum-ciphersuites.md, Phase 1).
         */
        internal fun hasRequiredOrdinaryComponents(
            tlsEncodedKeyPackage: ByteArray,
            required: List<Int> = GIZA_ORDINARY_SUPPORTED_COMPONENTS,
        ): Boolean = runCatching {
            val kp = KeyPackageUtils.decodeKeyPackage(tlsEncodedKeyPackage)
            AccountDevicesV1.advertised(kp.leafNode.extensions).containsAll(required)
        }.getOrDefault(false)

        private fun defaultElapsedMillis(): () -> Long {
            val origin = TimeSource.Monotonic.markNow()
            return { origin.elapsedNow().inWholeMilliseconds }
        }
    }

    private val logger = Logger.withTag(TAG)

    private fun observeActiveNostrKey() {
        scope.launch {
            // One flow for both local secrets and NIP-46 remote signers: anything with a
            // writeable `signer` notarizes its queues, and re-emitting the same identity
            // does not tear down the observers below.
            activeIdentityStateFlow
                .map { identity -> identity?.takeIf { it.canSign } }
                .distinctUntilChangedBy { identity ->
                    identity?.let { Triple(it.id, it.kind, it.nostrPublicKey) }
                }
                .collectLatest { identity ->
                    val signer = identity?.signer ?: return@collectLatest
                    val keyPair = identity.toKeyPair()
                    logger.d("Notary observing (${identity.kind}): ${identity.nostrPublicKey}")

                    try {
                        val retired = marmotRepository.retireSupersededKeyPackageBundles(signer.pubKey)
                        if (retired > 0) {
                            logger.i { "Retired $retired superseded KeyPackage bundle(s) for ${signer.pubKey.take(8)}…" }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        logger.w(e) { "Failed to retire superseded KeyPackage bundles for ${signer.pubKey.take(8)}…" }
                    }

                    // The observers run as children of collectLatest: when the active
                    // identity changes they are cancelled, so they never process events for
                    // a stale profile and never run in duplicate.
                    coroutineScope {
                        launch { observeUnsignedNostrEvents(signer, keyPair) }
                        launch { observeUnsealedGiftWrapPayloads(signer) }
                        launch { observeOwedDeliveryReceipts(signer.pubKey) }
                        launch { observeUnprocessedMarmotInnerEvents(signer) }
                        launch { observeActiveMarmotKeyPackageBundles(signer) }
                        launch { backfillActiveKeyPackageBroadcasts(signer.pubKey) }
                    }
                }
        }
    }

    init {
        observeActiveNostrKey()
    }

    /**
     * Where a signed event goes.
     *
     * Most events go to the default DM relays. Metadata also goes to the finder set,
     * matching manual profile rebroadcast, so peers with different DM defaults can
     * resolve it. A KeyPackage also goes to the account's NIP-65 write set, because
     * that is where `transports/nostr.md` has a conformant peer look for it -- "there
     * is no dedicated KeyPackage relay list" -- and a package published only where the
     * legacy kind:10051 points is invisible to them. Union rather than replace, so a
     * peer still on the MIP-era path keeps finding us on the relays it always did.
     */
    private suspend fun publishRelaysFor(event: Event): List<String> = when (event.kind) {
        MetadataEvent.KIND -> mobi.giza.compose.nostr.Relays.eventFinderRelaySet.map { it.url }
        KeyPackageEvent.KIND -> keyPackagePublishRelaysFor(event.pubKey)
        else -> mobi.giza.compose.nostr.Relays.DefaultDMRelayList.map { it.url }
    }

    private suspend fun keyPackagePublishRelaysFor(publicKey: HexKey): List<String> {
        val defaults = mobi.giza.compose.nostr.Relays.DefaultDMRelayList
        val outbox = nostrRepository.getNostrEvent(publicKey, AdvertisedRelayListEvent.KIND)
            ?.let { SignInSync.writeRelaysOf(it.tags, alreadyAsked = emptyList()) }
            .orEmpty()

        return KeyPackageFetcher.publishRelaysFor(
            myOutbox = outbox,
            legacyKeyPackageRelayList = defaults,
        ).map { it.url }
    }

    private enum class NotarizationOutcome {
        SUCCEEDED,
        DEFERRED,
        TRANSIENT_FAILURE,
        REJECTED,
    }

    private class SnapshotBox<T>(val generation: Long, val rows: List<T>)

    private fun backoffForAttempt(attempt: Int): Duration {
        val shift = (attempt - 1).coerceIn(0, 10)
        val factor = 1L shl shift
        val baseMs = initialRetryBackoff.inWholeMilliseconds.coerceAtLeast(1L)
        val maxMs = maxRetryBackoff.inWholeMilliseconds.coerceAtLeast(baseMs)
        val computed = if (baseMs > maxMs / factor) maxMs else baseMs * factor
        return computed.milliseconds
    }

    // Keeps one failing item from killing the collector for the rest of the session, and
    // classifies the failure so transient timeouts/errors retry with backoff while explicit
    // user/policy rejections do not spam the remote signer.
    private suspend inline fun guardNotarizationOutcome(
        what: String,
        block: () -> NotarizationOutcome,
    ): NotarizationOutcome =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: SignerExceptions.TimedOutException) {
            logger.w("Remote signer timed out during $what; scheduling retry")
            NotarizationOutcome.TRANSIENT_FAILURE
        } catch (e: SignerExceptions.ManuallyUnauthorizedException) {
            logger.w("Remote signer rejected $what; not auto-retrying")
            NotarizationOutcome.REJECTED
        } catch (e: SignerExceptions.AutomaticallyUnauthorizedException) {
            logger.w("Remote signer denied $what automatically; not auto-retrying")
            NotarizationOutcome.REJECTED
        } catch (e: Throwable) {
            logger.e("Notarization failed: $what", e)
            NotarizationOutcome.TRANSIENT_FAILURE
        }

    private suspend inline fun guardNotarization(what: String, block: () -> Unit): NotarizationOutcome =
        guardNotarizationOutcome(what) {
            block()
            NotarizationOutcome.SUCCEEDED
        }

    /**
     * Processes each queue emission serially while retrying rows that fail transiently with
     * per-row exponential backoff — so a lone timed-out item recovers without waiting for
     * unrelated Room activity or an app restart, without cancelling an in-flight publish on
     * Room writes, without auto-retrying rows explicitly rejected by the signer, and without
     * re-processing a backlog of stale Room snapshots buffered during slow remote-signer calls.
     */
    private suspend fun <T> collectQueueWithRetry(
        source: Flow<List<T>>,
        rowKey: (T) -> Any,
        processRow: suspend (T) -> NotarizationOutcome,
    ) = coroutineScope {
        val latestSnapshot = MutableStateFlow<SnapshotBox<T>?>(null)
        val wakeups = Channel<Unit>(Channel.CONFLATED)
        val sourceJob = launch {
            var generation = 0L
            source.collect { rows ->
                latestSnapshot.value = SnapshotBox(++generation, rows)
                wakeups.trySend(Unit)
            }
        }

        var lastProcessedGeneration = 0L
        var latestRows: List<T> = emptyList()
        var scheduledRetry: Job? = null
        val attemptsByRow = mutableMapOf<Any, Int>()
        val nextRetryAt = mutableMapOf<Any, Long>()
        val rejectedRows = mutableSetOf<Any>()
        val succeededAtGeneration = mutableMapOf<Any, Long>()

        try {
            for (ignored in wakeups) {
                val box = latestSnapshot.value ?: continue
                val isNewSnapshot = box.generation != lastProcessedGeneration
                val now = elapsedMillis()
                val rowsToProcess = if (isNewSnapshot) {
                    lastProcessedGeneration = box.generation
                    latestRows = box.rows
                    val activeKeys = latestRows.map(rowKey).toSet()
                    attemptsByRow.keys.retainAll(activeKeys)
                    nextRetryAt.keys.retainAll(activeKeys)
                    rejectedRows.retainAll(activeKeys)
                    succeededAtGeneration.keys.retainAll(activeKeys)
                    latestRows.filter { row ->
                        val key = rowKey(row)
                        if (key in rejectedRows) return@filter false
                        val completedGen = succeededAtGeneration[key]
                        if (completedGen != null && box.generation <= completedGen) return@filter false
                        val dueAt = nextRetryAt[key]
                        dueAt == null || now >= dueAt
                    }
                } else {
                    latestRows.filter { row ->
                        val key = rowKey(row)
                        if (key in rejectedRows) return@filter false
                        val dueAt = nextRetryAt[key] ?: return@filter false
                        now >= dueAt
                    }
                }

                for (row in rowsToProcess) {
                    val key = rowKey(row)
                    when (processRow(row)) {
                        NotarizationOutcome.SUCCEEDED -> {
                            attemptsByRow.remove(key)
                            nextRetryAt.remove(key)
                            rejectedRows.remove(key)
                            succeededAtGeneration[key] = latestSnapshot.value?.generation ?: lastProcessedGeneration
                        }
                        NotarizationOutcome.DEFERRED -> {
                            attemptsByRow.remove(key)
                            nextRetryAt.remove(key)
                            rejectedRows.remove(key)
                            succeededAtGeneration.remove(key)
                        }
                        NotarizationOutcome.REJECTED -> {
                            attemptsByRow.remove(key)
                            nextRetryAt.remove(key)
                            succeededAtGeneration.remove(key)
                            rejectedRows.add(key)
                        }
                        NotarizationOutcome.TRANSIENT_FAILURE -> {
                            succeededAtGeneration.remove(key)
                            val attempt = (attemptsByRow[key] ?: 0) + 1
                            attemptsByRow[key] = attempt
                            if (attempt <= maxTransientRetries) {
                                nextRetryAt[key] = elapsedMillis() + backoffForAttempt(attempt).inWholeMilliseconds
                            } else {
                                nextRetryAt.remove(key)
                                logger.w("Exhausted $maxTransientRetries automatic retries for row $key")
                            }
                        }
                    }
                }

                scheduledRetry?.cancel()
                scheduledRetry = null
                val earliestDueAt = nextRetryAt.values.minOrNull()
                if (earliestDueAt != null) {
                    val waitMs = (earliestDueAt - elapsedMillis()).coerceAtLeast(0L)
                    scheduledRetry = launch {
                        delay(waitMs.milliseconds)
                        wakeups.trySend(Unit)
                    }
                }
            }
        } finally {
            scheduledRetry?.cancel()
            sourceJob.cancel()
        }
    }

    /**
     * Sign and publish everything queued for this key, not just the lowest kind.
     *
     * The last of the notary's three queues to be a single row, and the one already
     * observed to stall: `NostrDao.commitPublishedNostrEvent` carries the account of an
     * indexing throw rolling `signedAt` back, after which nothing queued behind that row
     * was ever signed. That was fixed by moving indexing out of the transaction, which
     * closed the one known way in and left the queue as narrow as it was.
     *
     * `UnsignedNostrEvent.equals` is a plain value comparison, so this was the frozen
     * variant rather than the retrying one: the failed row's re-emission compared equal to
     * the last, `distinctUntilChanged` dropped it, and the collector saw nothing again for
     * the life of the session. Both go, for the reason given on
     * [observeUnprocessedMarmotInnerEvents].
     *
     * Serially and in the query's order: kind 0 is what NavigationViewModel is waiting on,
     * and a replaceable kind queued twice must go out oldest first or the older one wins.
     */
    private suspend fun observeUnsignedNostrEvents(
        signer: NostrSigner,
        keyPair: KeyPair,
    ) {
        logger.i { "observeUnsignedNostrEvents: ${signer.pubKey}" }
        collectQueueWithRetry(
            source = nostrRepository.observeUnsignedNostrEvents(publicKey = signer.pubKey),
            rowKey = { it.id },
        ) { unsignedNostrEvent ->
            // Per row: a publish that throws rolls back its own transaction and
            // nothing else, so the row stays queued for the next pass and the rest of
            // the account's events still go out.
            guardNotarization("unsigned event ${unsignedNostrEvent.id} (kind ${unsignedNostrEvent.kind})") {
                logger.d("Unsigned: ${unsignedNostrEvent.kind}")
                val content = unsignedNostrEvent.privateTags?.let {
                    PrivateTagsInContent.encryptNip44(it, signer)
                } ?: unsignedNostrEvent.content
                val createdAt = unsignedNostrEvent.createdAt.epochSeconds
                val event: Event = signer.sign(
                    createdAt = createdAt,
                    kind = unsignedNostrEvent.kind,
                    tags = unsignedNostrEvent.tags,
                    content = content,
                )
                require(event.verify() && event.matchesSigningRequest(
                    requestedPublicKey = unsignedNostrEvent.pubKey,
                    requestedCreatedAt = createdAt,
                    requestedKind = unsignedNostrEvent.kind,
                    requestedTags = unsignedNostrEvent.tags,
                    requestedContent = content,
                )) { "Signer returned an event that does not match the signing request" }
                logger.d("Signed: id=${event.id.take(8)}… kind=${event.kind}")

                nostrRepository.publishNostrEvent(
                    unsignedNostrEvent,
                    NostrEvent(
                        id = event.id,
                        pubKey = event.pubKey,
                        kind = event.kind,
                        tags = event.tags,
                        content = event.content,
                        createdAt = Instant.fromEpochSeconds(event.createdAt),
                        sig = event.sig,
                        unsignedNostrEventId = unsignedNostrEvent.id
                    ),
                    relayURLs = publishRelaysFor(event),
                    activeKeyPair = keyPair
                )
            }
        }
    }


    /**
     * Seal everything queued for sealing, not just the oldest thing.
     *
     * Same shape as [observeUnprocessedMarmotInnerEvents] and a harder stop. A payload
     * `sealGiftWrapPayload` declines to seal keeps `giftWrapSealId` null, so it came back
     * as the head of the next emission -- and `GiftWrapPayload.equals` is a plain value
     * comparison, so `distinctUntilChanged` read that as nothing having changed and
     * dropped it. One refusal and nothing on this queue was collected again for the rest
     * of the session, whatever was queued afterwards.
     */
    private suspend fun observeUnsealedGiftWrapPayloads(
        signer: NostrSigner,
    ) {
        logger.i { "observeUnsealedGiftWrapPayloads: ${signer.pubKey}" }
        collectQueueWithRetry(
            source = chatRepository.observeUnsealedGiftWrapPayloads(publicKey = signer.pubKey),
            rowKey = { it.id },
        ) { giftWrapPayload ->
            guardNotarizationOutcome("gift wrap payload ${giftWrapPayload.id}") {
                logger.d("seal and deliver giftWrapPayload: id=${giftWrapPayload.id.take(8)}… kind=${giftWrapPayload.kind}")

                if (chatRepository.sealGiftWrapPayload(giftWrapPayload, signer = signer)) {
                    NotarizationOutcome.SUCCEEDED
                } else {
                    NotarizationOutcome.DEFERRED
                }
            }
        }
    }

    /**
     * Sends the delivery receipts this identity owes, in batches (docs/delivery-receipts.md, R4).
     * The window counts from the oldest one owed and its length is random, so a receipt says less
     * about the moment a message arrived. Flushing changes the oldest, which starts the next wait;
     * a newer debt arriving during the wait does not restart it.
     */
    private suspend fun observeOwedDeliveryReceipts(publicKey: String) {
        collectQueueWithRetry(
            source = chatRepository.observeOldestOwedDeliveryReceipt(publicKey).map { listOfNotNull(it) },
            rowKey = { publicKey },
        ) { oldest ->
            val randomSeconds = kotlin.random.Random.nextLong(
                mobi.giza.compose.nostr.DeliveryReceipt.MIN_DELAY_SECONDS,
                mobi.giza.compose.nostr.DeliveryReceipt.MAX_DELAY_SECONDS + 1,
            )
            val dueAt = mobi.giza.compose.managers.DeliveryReceipts.dueAt(oldest, randomSeconds)
            val wait = dueAt - kotlin.time.Clock.System.now()
            if (wait.isPositive()) delay(wait)
            try {
                chatRepository.flushDeliveryReceipts(publicKey)
                // A flush completes a database snapshot, not an individual row. Leave completion
                // unmarked so a debt that arrived during this flush is evaluated on its own wakeup.
                NotarizationOutcome.DEFERRED
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.e("Could not send owed delivery receipts", e)
                NotarizationOutcome.TRANSIENT_FAILURE
            }
        }
    }

    /**
     * Encrypt and send everything a marmot room has queued, not just the oldest thing.
     *
     * The queue used to arrive one row at a time and the row only left it by being sent,
     * so a message that could never be encrypted was a stopper: it came back at the head
     * of every later emission and everything behind it -- in every room this key belongs
     * to -- waited on a send that was never going to happen. Those messages show in the
     * chat as unsealed, and stay that way.
     *
     * `distinctUntilChanged` went with it. A queue re-emits because its table changed,
     * which is the signal to look again; comparing that emission against the last one
     * asks "is this new work?" when the question is "is there work left?". Here it
     * happened to suppress nothing -- `MarmotInnerEvent.equals` compares an `@Ignore`d
     * per-instance Logger, so no two reads of a row are ever equal -- which is not a
     * property to leave a queue standing on. Next door, where the payload's equals is an
     * honest value comparison, it dropped every emission after the first refusal.
     *
     * Serially, in the order the query gives them: each send ratchets its room's MLS
     * state forward and writes it back, and `encryptAndSendMarmotInnerEvent` reads that
     * state fresh per row. Two sends for one room in parallel would encrypt from the same
     * generation and one of them would be undecryptable.
     */
    private suspend fun observeUnprocessedMarmotInnerEvents(
        signer: NostrSigner,
    ) {
        logger.i { "observeUnprocessedMarmotInnerEvents: ${signer.pubKey}" }
        collectQueueWithRetry(
            source = marmotRepository.observeUnprocessedMarmotInnerEvents(publicKey = signer.pubKey),
            rowKey = { it.id },
        ) { marmotInnerEvent ->
            // Per row, so one that cannot be encrypted costs only itself. It stays
            // queued and is tried again on the next pass -- a room whose state has
            // not caught up yet is worth retrying, and one that never will is at
            // least no longer standing in front of anybody.
            guardNotarization("marmot inner event ${marmotInnerEvent.id}") {
                logger.d("encrypt and broadcast: id=${marmotInnerEvent.id.take(8)}… kind=${marmotInnerEvent.kind}")

                marmotRepository.encryptAndSendMarmotInnerEvent(
                    marmotInnerEvent,
                    signer = signer,
                )
            }
        }
    }


    /**
     * Keeps one publishable bundle per Marmot profile this app publishes on the
     * relays -- the current one alone since the legacy slot was retired
     * (docs/marmot-v2.md, Phase 9). A legacy bundle still active from before then is
     * left to be consumed, and not replaced.
     *
     * A bundle leaves the active set when a Welcome consumes it or the user rotates
     * it, and whichever profile is then left without one gets a fresh package. Per
     * profile rather than "any bundle at all", because a peer on the current profile
     * consumes only the current-profile package and the legacy one still being active
     * would otherwise mean nothing is republished for them.
     */
    private suspend fun observeActiveMarmotKeyPackageBundles(
        signer: NostrSigner,
    ) {
        logger.i { "observeActiveMarmotKeyPackageBundles: ${signer.pubKey}" }
        val missingProfileBatches = marmotRepository.observeActiveMarmotKeyPackageBundles(
            publicKey = signer.pubKey
        ).distinctUntilChanged().map { activeBundles ->
            // The current profile is covered by a package of each suite the account runs, each
            // advertising what its packages now do (docs/post-quantum-ciphersuites.md, Phases 1 and 3).
            val covered = MarmotProfile.PUBLISHED.filter { profile ->
                if (profile == MarmotProfile.CURRENT) {
                    PqIdentityProofs.coversCurrentProfile(activeBundles, signer)
                } else {
                    activeBundles.any { it.profileOrLegacy == profile }
                }
            }.toSet()
            val missing = MarmotProfile.PUBLISHED.filterNot { it in covered }.toSet()
            if (missing.isEmpty()) emptyList() else listOf(missing)
        }

        collectQueueWithRetry(
            source = missingProfileBatches,
            rowKey = { it },
        ) { missing ->
            guardNotarization("key package bundle for ${signer.pubKey}") {
                delay(initialKeyPackageDelay)
                // TODO: We shouldn't try to create a key package without profile
                //  we should be check profile in the query to get updates
                logger.d("Need to create new key package bundle(s): $missing")
                // Only what is missing: a consumed `0x0020` package refills its own slot and
                // leaves a current primary in place (docs/post-quantum-ciphersuites.md, Phase 3).
                marmotRepository.refillMarmotKeyPackageSlots(
                    signer = signer,
                    profiles = missing,
                )
            }
        }
    }

    /**
     * Re-queues already-signed active KeyPackages onto any newly configured default DM or NIP-65
     * outbox relay that has no prior broadcast request (e.g., when a device upgrades into a new
     * `GIZA_DM_RELAYS` build with an existing active bundle).
     */
    private suspend fun backfillActiveKeyPackageBroadcasts(publicKey: HexKey) {
        marmotRepository.observeActiveMarmotKeyPackageBundles(publicKey)
            .map { bundles ->
                bundles.filter { it.profileOrLegacy in MarmotProfile.PUBLISHED }.map { it.id }.toSet()
            }
            .distinctUntilChanged()
            .collect { activeIds ->
                if (activeIds.isEmpty()) return@collect
                try {
                    val targetRelays = keyPackagePublishRelaysFor(publicKey)
                    val enqueued = marmotRepository.ensureActiveKeyPackageBroadcasts(
                        publicKey = publicKey,
                        targetRelays = targetRelays,
                    )
                    if (enqueued > 0) {
                        logger.i { "Backfilled $enqueued KeyPackage broadcast(s) onto $targetRelays for ${publicKey.take(8)}…" }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    logger.w(e) { "Failed to backfill KeyPackage broadcasts for ${publicKey.take(8)}…" }
                }
            }
    }

}
