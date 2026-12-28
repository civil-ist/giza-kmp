package mobi.giza.compose.managers

import mobi.giza.compose.database.LinkPreviewRevokedException
import mobi.giza.compose.database.model.BroadcastStatus
import mobi.giza.compose.database.model.BroadcastNostrEventRequest
import mobi.giza.compose.database.model.SynchronizeNostrEventRequest
import mobi.giza.compose.database.model.intermdiate.LocalBroadcastNostrEventRequest
import mobi.giza.compose.database.model.types.SynchronizationFilter
import mobi.giza.compose.network.dto.toRelayDTO
import mobi.giza.compose.AppLifecycle
import mobi.giza.compose.managers.LiveSubscriptionManager
import mobi.giza.compose.network.relays.RelayPool
import mobi.giza.compose.network.relays.RelaysSocketManager
import mobi.giza.compose.network.relays.isRelayBackPressure
import mobi.giza.compose.network.sockets.NostrIncomingMessage
import mobi.giza.compose.network.sockets.DefaultNostrSocketClientFactory
import mobi.giza.compose.network.sockets.NostrSocketClientFactory
import mobi.giza.compose.repository.CachingImportRepository
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.repository.RelayRepository
import co.touchlab.kermit.Logger
import com.vitorpamplona.negentropy.Negentropy
import com.vitorpamplona.negentropy.storage.StorageVector
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.commands.toRelay.CloseCmd
import com.vitorpamplona.quartz.nip01Core.relay.commands.toRelay.ReqCmd
import com.vitorpamplona.quartz.nip01Core.relay.filters.Filter
import com.vitorpamplona.quartz.nip77Negentropy.NegCloseCmd
import com.vitorpamplona.quartz.nip77Negentropy.NegMsgCmd
import com.vitorpamplona.quartz.nip77Negentropy.NegOpenCmd
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.toKeyPair
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import mobi.giza.compose.nostr.FailedBroadcastRetryTracker
import mobi.giza.compose.nostr.normalizedRelayComparisonKey
import kotlin.time.Clock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.timeout
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import mobi.giza.compose.nostr.GroupBackfill
import com.vitorpamplona.quartz.nip65RelayList.AdvertisedRelayListEvent
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import mobi.giza.compose.nostr.SignInSync
import kotlinx.coroutines.sync.withPermit
import mobi.giza.compose.managers.ConfederationPublisher
import mobi.giza.compose.managers.GroupInboxPublisher
import mobi.giza.compose.repository.GroupInboxRepository
import mobi.giza.compose.repository.ConfederationRepository
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class SynchronizationEngine(
    val activeIdentityStateFlow: StateFlow<Identity?>,
    val nostrRepository: NostrRepository,
    val chatRepository: ChatRepository,
    val relayRepository: RelayRepository,
    val scope: CoroutineScope,
    val confederationRepository: ConfederationRepository? = null,
    val groupDmRepository: mobi.giza.compose.repository.GroupDmRepository? = null,
    val groupInboxRepository: GroupInboxRepository? = null,
    private val database: mobi.giza.compose.database.GizaDatabase? = null,
    nostrSocketClientFactory: NostrSocketClientFactory = DefaultNostrSocketClientFactory,
    internal val failedBroadcastRetryTracker: FailedBroadcastRetryTracker = FailedBroadcastRetryTracker(),
    internal val maxConcurrentPublishes: Int = MAX_CONCURRENT_PUBLISHES,
    internal val reservedConnectedPublishSlots: Int = RESERVED_CONNECTED_PUBLISH_SLOTS,
    internal val maxConcurrentPublishesPerConnectedRelay: Int = MAX_CONCURRENT_PUBLISHES_PER_CONNECTED_RELAY,
    internal val maxConcurrentPublishesPerDisconnectedRelay: Int = MAX_CONCURRENT_PUBLISHES_PER_DISCONNECTED_RELAY,
    internal val deviceGroupRetryDelay: (Int) -> kotlin.time.Duration =
        mobi.giza.compose.database.repository.DatabaseNostrRepository::defaultDeviceGroupRetryDelay,
) {

    val relaysSocketManager = RelaysSocketManager(
        activeIdentityStateFlow = activeIdentityStateFlow,
        nostrSocketClientFactory = nostrSocketClientFactory,
        cachingImportRepository = CachingImportRepository.NO_OP_CACHING_IMPORT_REPOSITORY,
        relayRepository = relayRepository,
    )

    /**
     * The chat subscriptions that stay open while a wallet is active. Built here because it
     * has to share this class's RelaysSocketManager — a second one would mean a second
     * RelayPool and a duplicate socket per relay.
     */
    private val liveSubscriptionManager = LiveSubscriptionManager(
        relaysSocketManager = relaysSocketManager,
        nostrRepository = nostrRepository,
        chatRepository = chatRepository,
        holdConnections = AppLifecycle.holdConnections,
        confederationRepository = confederationRepository,
        groupDmRepository = groupDmRepository,
        groupInboxRepository = groupInboxRepository,
        database = database,
    )

    /** Sends the confederation events this device signed for (docs/confederation.md, D9). */
    private val confederationPublisher = confederationRepository?.let {
        ConfederationPublisher(repository = it, transport = relaysSocketManager)
    }

    /** Sends the group's signed 10050s and message wraps (docs/group-threshold-ecdh.md, D8 and D10). */
    private val groupDmPublisher = groupDmRepository?.let {
        mobi.giza.compose.managers.GroupDmPublisher(repository = it, transport = relaysSocketManager)
    }

    /** Sends what this device owes relays for its groups' inboxes (docs/group-inbox.md, D7). */
    private val groupInboxPublisher = groupInboxRepository?.let {
        GroupInboxPublisher(repository = it, transport = relaysSocketManager)
    }

    internal var beforeLinkPreviewRegisterForTest: (suspend (Long) -> Unit)? = null
    internal var afterBroadcastWorkerExitForTest: ((Long) -> Unit)? = null
    internal var beforeSubscriptionSlotForTest: (suspend (mobi.giza.compose.database.model.NegentropySynchronizeRequest) -> Unit)? = null
    internal var afterSameSecondExchangeForTest: ((String) -> Unit)? = null
    internal var syncRequestRetryDelayForTest: ((Int) -> kotlin.time.Duration)? = null
    internal var maxSyncRequestRetriesForTest: Int? = null

    private val syncRequestFailureMutex = Mutex()
    private val syncRequestFailureCounts = mutableMapOf<String, Int>()

    /**
     * The crowded seconds whose exchange this process has claimed and not finished -- waiting for a
     * [subscriptionSlots] permit or running -- with how many of them each has. Their rows read `sent`
     * and age from the claim, so a backlog can carry one past the sweep's window while it is still on
     * its way. The sweep leaves these alone, since a second exchange on the same subscription id would
     * close the first. Counted, because a page retried meanwhile asks for the same second again, and
     * the first of its two exchanges to end must not unmark the other.
     */
    private val liveSameSecond = MutableStateFlow<Map<String, Int>>(emptyMap())

    companion object {
        private const val TAG = "SynchronizationEngine"

        internal const val MAX_CONCURRENT_PUBLISHES = 16

        internal const val RESERVED_CONNECTED_PUBLISH_SLOTS = 4

        internal const val MAX_CONCURRENT_PUBLISHES_PER_CONNECTED_RELAY = 2

        internal const val MAX_CONCURRENT_PUBLISHES_PER_DISCONNECTED_RELAY = 1

        /**
         * Well under the ~20-per-connection cap relays commonly enforce, and applied
         * across all relays rather than per relay, which keeps the emulator's socket
         * count sane too.
         */
        private const val MAX_CONCURRENT_SUBSCRIPTIONS = 4

        /**
         * Hard ceiling on a single publish attempt, covering the suspend calls that open the
         * socket as well as the response flow, so a request can never sit in "processing".
         */
        private val PUBLISH_ATTEMPT_TIMEOUT = (RelayPool.PUBLISH_TIMEOUT * 2).milliseconds

        /** How long the broadcast pump waits before reading its queue again after a failed read (Curare's F8). */
        private val BROADCAST_QUEUE_RETRY_DELAY = 1.seconds

        /** Cadence for sweeping `failed` broadcasts whose target relay is connected. */
        private val FAILED_BROADCAST_RETRY_SWEEP_INTERVAL = 30.seconds

        /**
         * Hard ceiling on one REQ or negentropy exchange. Both hold a subscription slot for
         * their whole life, and a relay that opens a subscription and then goes quiet owes us
         * no EOSE — without a bound, four such relays park every slot and the queue behind
         * them never drains. Generous rather than tight: the cost of cutting a slow but live
         * download short is re-fetching it next pass, and a REQ can carry MAX_IDS_PER_REQ ids.
         */
        private val SUBSCRIPTION_TIMEOUT = 120.seconds

        /**
         * Backstop for a peer whose ranges never converge. Each round splits the disagreeing
         * ranges 16 ways, so a well-behaved exchange over even a very large set settles in a
         * handful; this only bounds the pathological case.
         */
        private const val MAX_NEGENTROPY_ROUNDS = 32

        /**
         * Ids per fallback REQ. Relays cap the size of a filter's `ids` array (1000 is the
         * common limit), and a first sync can reconcile far more than that.
         */
        private const val MAX_IDS_PER_REQ = 500

        /** Max attempts for a transiently failing [SynchronizeNostrEventRequest] before marking it `failed`. */
        internal const val DEFAULT_MAX_SYNC_REQUEST_RETRIES = 4

        internal fun defaultSyncRequestRetryDelay(attempt: Int): kotlin.time.Duration =
            minOf(2L shl minOf((attempt - 1).coerceAtLeast(0), 4), 30L).seconds

        /**
         * Classifies per-event failures that can never succeed on retry (e.g., an undecryptable
         * or spoofed NIP-59 gift wrap addressed to our pubkey), inspecting the cause chain safely.
         */
        internal fun isPermanentPerEventSyncFailure(throwable: Throwable): Boolean {
            val visited = mutableSetOf<Throwable>()
            var current: Throwable? = throwable
            var depth = 0
            while (current != null && depth < 5 && visited.add(current)) {
                when (current) {
                    is mobi.giza.compose.exceptions.GiftWrapUnsealException,
                    is mobi.giza.compose.exceptions.GiftWrapSealDecryptionException,
                    is mobi.giza.compose.exceptions.GiftWrapImpersonationException,
                    is mobi.giza.compose.exceptions.GiftWrapPayloadUnsupportedException,
                    -> return true
                }
                current = current.cause
                depth++
            }
            return false
        }

        private const val NOSTR_EVENT_ID_HEX_LENGTH = 64

        /** How often a crowded second's stale reconciliation is looked for while an identity is active. */
        private val SAME_SECOND_SWEEP_INTERVAL = 5.minutes

        /**
         * How long a crowded second's reconciliation may sit claimed, with no exchange of this
         * process holding it ([liveSameSecond]), before it is asked again: well past
         * [SUBSCRIPTION_TIMEOUT], so a relay that keeps timing out is not asked at the sweep's pace.
         */
        private val SAME_SECOND_STALE_AFTER = 10.minutes

        /** The REQs that fetch what a reconciliation found only the relay has, a chunk of ids each. */
        internal fun fetchesFor(
            negentropySynchronizeRequest: mobi.giza.compose.database.model.NegentropySynchronizeRequest,
            needIds: Collection<String>,
        ): List<SynchronizeNostrEventRequest> =
            needIds.chunked(MAX_IDS_PER_REQ).map { chunk ->
                SynchronizeNostrEventRequest(
                    purpose = negentropySynchronizeRequest.purpose,
                    synchronizationFilters = arrayOf(
                        SynchronizationFilter(
                            ids = chunk.toTypedArray()
                        )
                    ),
                    relayURL = negentropySynchronizeRequest.relayURL,
                    level = negentropySynchronizeRequest.level,
                    // Its owner's, not whoever is active by the time they are queued: after a switch
                    // that is the next identity, whose pump the owner's fetches would wait behind.
                    ownerPublicKey = negentropySynchronizeRequest.ownerPublicKey,
                )
            }

        private val mutex = Mutex()
    }

    private val logger = Logger.withTag(TAG)

    /** Guards the one-shot startup requeue against a second active-wallet emission. */
    private var hasRequeuedStaleBroadcasts = false
    private var hasRequeuedStaleSyncRequests = false

    /** Mutex serializing periodic/reconnect retry sweeps for [failedBroadcastRetryTracker]. */
    private val failedBroadcastRetryMutex = Mutex()

    /**
     * Caps how many REQ/NEG-OPEN subscriptions may be open at once.
     *
     * The queue advances the moment a request is marked "sent", so without this the
     * pump opened a subscription per pending row with nothing awaiting the previous
     * one — relays answered with "too many concurrent REQs" and, because a NOTICE is
     * delivered to every collector on the socket, logged it once per open collector.
     * Requests queue on this semaphore instead, so the backlog still drains, just not
     * all at once.
     *
     * Live subscriptions are deliberately outside this budget (see LiveSubscriptionManager):
     * a subscription that never finishes would hold a permit forever. The two have to be
     * read together against what a relay tolerates per connection, not separately.
     */
    private val subscriptionSlots = Semaphore(MAX_CONCURRENT_SUBSCRIPTIONS)

    /**
     * Keeps one bad request from killing the pump that is draining the queue. Mirrors
     * `NotaryEngine.guardNotarization`.
     */
    private inline fun guardPump(what: String, block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger.e("Synchronization step failed: $what", e)
        }
    }

    init {
        require(maxConcurrentPublishes > 0) { "maxConcurrentPublishes must be positive" }
        require(reservedConnectedPublishSlots in 0 until maxConcurrentPublishes) {
            "reservedConnectedPublishSlots ($reservedConnectedPublishSlots) must be in 0 until $maxConcurrentPublishes"
        }
        require(maxConcurrentPublishesPerConnectedRelay > 0) {
            "maxConcurrentPublishesPerConnectedRelay must be positive"
        }
        require(maxConcurrentPublishesPerDisconnectedRelay > 0) {
            "maxConcurrentPublishesPerDisconnectedRelay must be positive"
        }

        // Keep failed-broadcast retry tracking synchronized with terminal outcomes from ALL paths
        // (direct publish AND relay echo reconciliation) across the entire process lifetime.
        scope.launch {
            nostrRepository.terminalBroadcastRequestIds.collect { requestId ->
                failedBroadcastRetryMutex.withLock {
                    failedBroadcastRetryTracker.clear(requestId)
                }
            }
        }
        scope.launch {
            activeIdentityStateFlow.collectLatest { identity ->
                logger.d("Synchronization identity: $identity")
                identity?.let {
                    // Through the helper, never by hand: a read-only identity has no private
                    // key, and quartz's KeyPair given neither key generates a fresh one.
                    val keyPair = identity.toKeyPair()

                    // Anything a previous run left mid-flight is ours to retry: it was flipped to
                    // "processing" before the publish and nothing observes that status, so
                    // without this it would sit in the table forever. Once per process only —
                    // collectLatest can fire again on a wallet switch, and re-running it then
                    // would resurrect rows whose publish is still in flight.
                    if (!hasRequeuedStaleBroadcasts) {
                        val broadcastSucceeded = try {
                            nostrRepository.requeueStaleBroadcastNostrEventRequests()
                            true
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            logger.e("Failed to requeue stale broadcasts", t)
                            false
                        }
                        if (broadcastSucceeded) {
                            hasRequeuedStaleBroadcasts = true
                        }
                    }
                    if (!hasRequeuedStaleSyncRequests) {
                        val syncSucceeded = try {
                            nostrRepository.requeueStaleSentSynchronizeNostrEventRequests()
                            // A crowded second's reconciliation cut off by the last run: the only
                            // record of what is past the relay's cap in that second (NegentropySettlement).
                            // Timestamps are stored to the second, so the cut-off is the next one: a row
                            // claimed in the same second as this start is the last run's too.
                            requeueStaleSameSecond(olderThan = kotlin.time.Clock.System.now() + 1.seconds)
                            true
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            logger.e("Failed to requeue stale sent sync requests", t)
                            false
                        }
                        if (syncSucceeded) {
                            hasRequeuedStaleSyncRequests = true
                        }
                    }

                    // Run the three pumps as children of collectLatest so a wallet switch
                    // cancels them. Launching on `scope` (as this used to) escaped that
                    // cancellation and accumulated a duplicate set of collectors — each
                    // racing the same single-row queues with a stale key pair.
                    // supervisorScope, not coroutineScope: the three pumps are independent, and a
                    // throw in one must not take the other two down with it for the rest of the
                    // session. Each pump also guards its own per-request body (see guardPump).
                    supervisorScope {
                        launch(Dispatchers.IO) { observePendingSyncNostrEventRequests(keyPair) }
                        launch(Dispatchers.IO) { observePendingNegentropySynchronizeRequests(keyPair) }
                        launch(Dispatchers.IO) { sweepStaleSameSecondReconciliations() }
                        // A read-only identity runs the two pumps that read and neither of
                        // the two that write. The rule Phase 5 of docs/npub-sign-in.md
                        // leans on: such an identity never sends anything to a relay, not a
                        // signature and not a copy. The broadcast pump would find nothing --
                        // nothing is ever signed -- and the live subscriptions are the
                        // gift-wrap inbox and the group-membership follow, both fetching
                        // things this identity cannot open. Not asking is not an
                        // optimisation; it is the identity not asking for what it cannot use.
                        if (identity.canSign) {
                            // The wraps that arrived while another profile was open, or
                            // while this one held no key: opened now, before the live inbox
                            // starts, so the two are not opening the same wrap at once. Both
                            // are idempotent by event id; the order is about not doing the
                            // work twice. See docs/multiple-profiles.md, Phase 6.
                            runCatching { nostrRepository.reopenInbox(keyPair) }
                                .onSuccess { if (it > 0) logger.i { "Reopened $it gift wrap(s) that arrived while this profile was not open" } }
                                .onFailure { logger.e("Could not reopen the inbox", it) }
                            // A key ceremony moves when a message arrives, and nothing
                            // else moves it now that its members are not asked to.
                            // One that already holds what it needs -- an older build
                            // left it waiting on a tap, or the app died between storing
                            // a message and acting on it -- would sit still for good.
                            // After the reopen, since what that opened may be what it
                            // was waiting for. docs/automatic-key-ceremony.md, Phase 3.
                            // A share rotation is the same, past its one approval
                            // (docs/rotate-shares-single-approval.md, Phase 3).
                            runCatching { nostrRepository.resumeRunningCeremonies(keyPair) }
                                .onFailure { logger.e("Could not resume running key ceremonies", it) }
                            // The rooms joined before the Welcome wrote admin flags
                            // flag nobody until some commit arrives, and a robust
                            // group's admin room may never get one. Caught up here,
                            // once a start; a room already right is read, not
                            // written. docs/robust-group-admins.md, Phase 6.
                            runCatching { chatRepository.reconcileAdminFlags() }
                                .onFailure { logger.e("Could not bring admin flags in line", it) }
                            // Do NOT reset failedBroadcastRetryTracker on identity emission:
                            // BroadcastNostrEventRequest is a global table, so resetting here
                            // would refresh exhausted retry budgets whenever profiles switch (M11).
                            launch(Dispatchers.IO) { observePendingBroadcastNostrEventRequests(keyPair) }
                            launch(Dispatchers.IO) { retryFailedBroadcasts() }
                            // Runs until cancelled rather than draining a queue, but it
                            // belongs here for the same reason the pumps do: it needs the
                            // active wallet's key pair, and a wallet switch must tear it down.
                            launch(Dispatchers.IO) { liveSubscriptionManager.observe(keyPair) }
                            // Confederation events this device signed for, owed to relays
                            // until one takes them. docs/confederation.md, D9.
                            confederationPublisher?.let { publisher ->
                                launch(Dispatchers.IO) {
                                    runCatching { publisher.run() }
                                        .onFailure {
                                            if (it is CancellationException) throw it
                                            logger.e("Publishing confederation events stopped", it)
                                        }
                                }
                            }
                            // What the group's direct messages owe relays.
                            // docs/group-threshold-ecdh.md, D8 and D10.
                            groupDmPublisher?.let { publisher ->
                                launch(Dispatchers.IO) {
                                    runCatching { publisher.run() }
                                        .onFailure {
                                            if (it is CancellationException) throw it
                                            logger.e("Publishing the group's direct messages stopped", it)
                                        }
                                }
                            }
                            // The group inbox's announcements and replies this device
                            // owes relays. docs/group-inbox.md, D7 and D10.
                            groupInboxPublisher?.let { publisher ->
                                launch(Dispatchers.IO) {
                                    runCatching { publisher.run() }
                                        .onFailure {
                                            if (it is CancellationException) throw it
                                            logger.e("Publishing inbox events stopped", it)
                                        }
                                }
                            }
                            // A key ceremony this profile opened, taken from a key to a
                            // working room without anybody pressing a button: the key
                            // state proposed, a subgroup's certificate asked for, the
                            // room created. Here for the reason the live subscription
                            // is -- it needs the active key pair and must stop with it.
                            // docs/automatic-key-ceremony.md, Phase 6.
                            launch(Dispatchers.IO) {
                                runCatching { chatRepository.followThroughCeremonies(keyPair) }
                                    .onFailure {
                                        if (it is CancellationException) throw it
                                        logger.e("Following key ceremonies through stopped", it)
                                    }
                            }
                        }
                    }
                }
            }
        }

    }

    private suspend fun observePendingSyncNostrEventRequests(
        keyPair: KeyPair
    ): Unit = coroutineScope {
        logger.i { "observePendingSyncNostrEventRequests" }

        // This identity's requests and the ones nobody owns; another identity's wait for it.
        nostrRepository.observePendingSynchronizeNostrEventRequests(keyPair.pubKey.toHexKey()).distinctUntilChanged().collect { synchronizeNostrEventRequestOrNull ->
            synchronizeNostrEventRequestOrNull?.let { synchronizeNostrEventRequest ->
                guardPump("sync request ${synchronizeNostrEventRequest.id}") {
                    logger.i("synchronizeNostrEventRequest: $synchronizeNostrEventRequest")
                    val reqCommand = ReqCmd(
                        subId = synchronizeNostrEventRequest.id,
                        filters = synchronizeNostrEventRequest.synchronizationFilters.map { synchronizationFilter ->
                            Filter(
                                ids = synchronizationFilter.ids?.toList(),
                                authors = synchronizationFilter.authors?.toList(),
                                kinds = synchronizationFilter.kinds?.toList(),
                                tags = synchronizationFilter.tags,
                                tagsAll = synchronizationFilter.tagsAll,
                                since = synchronizationFilter.since?.epochSeconds,
                                until = synchronizationFilter.until?.epochSeconds,
                                limit = synchronizationFilter.limit,
                                search = synchronizationFilter.search
                            )
                        }
                    )

                    try {
                        nostrRepository.synchronizeNostrEventRequestProcessed(synchronizeNostrEventRequest)
                    } catch (e: CancellationException) {
                        withContext(NonCancellable) {
                            runCatching {
                                nostrRepository.resetSentSynchronizeNostrEventRequestToPending(synchronizeNostrEventRequest)
                            }.onFailure { logger.e("Failed to reset claimed sync request on cancellation", it) }
                        }
                        throw e
                    }

                    launch(Dispatchers.IO, start = CoroutineStart.ATOMIC) {
                        var subscriptionOpened = false
                        var interruptedByCancellation = false
                        val inFlightEventJobs = mutableListOf<Job>()
                        // The `created_at` of what this REQ returned, for a backfill to page from
                        // (GroupBackfill). Collected for every REQ; only a backfill reads it.
                        val received = mutableListOf<Long>()
                        val handlerFailureSignal = CompletableDeferred<Unit>()
                        try {
                            nostrRepository.beginSynchronizeRequestTracking(synchronizeNostrEventRequest)
                            val retryAttempt = mobi.giza.compose.database.repository.DatabaseNostrRepository
                                .parseDeviceGroupRetryAttempt(synchronizeNostrEventRequest.id)
                            if (retryAttempt > 0) {
                                val backoff = deviceGroupRetryDelay(retryAttempt)
                                if (backoff.isPositive()) delay(backoff)
                            }
                            val transientRetryAttempt = syncRequestFailureMutex.withLock {
                                syncRequestFailureCounts[synchronizeNostrEventRequest.id] ?: 0
                            }
                            if (transientRetryAttempt > 0) {
                                val backoff = (syncRequestRetryDelayForTest ?: ::defaultSyncRequestRetryDelay)(transientRetryAttempt)
                                if (backoff.isPositive()) delay(backoff)
                            }
                            subscriptionSlots.withPermit {
                                // Bounded for the same reason the negentropy exchange is: a relay
                                // that answers a REQ with neither EOSE nor CLOSED would otherwise
                                // hold a subscription slot for the life of the app.
                                subscriptionOpened = true
                                withTimeoutOrNull(SUBSCRIPTION_TIMEOUT) {
                            relaysSocketManager.query(
                                reqCommand,
                                synchronizeNostrEventRequest.relayURL
                            ).collect { nostrIncomingMessage ->
                                when (nostrIncomingMessage) {
                                    is NostrIncomingMessage.EventMessage -> {
                                        nostrIncomingMessage.nostrEvent?.let { received += it.createdAt.epochSeconds }
                                        inFlightEventJobs.removeAll { it.isCompleted }
                                        inFlightEventJobs += launch(Dispatchers.IO) {
                                            nostrIncomingMessage.nostrEvent?.let { nostrEvent ->
                                                try {
                                                    logger.d("Import message: id=${nostrEvent.id.take(8)}… kind=${nostrEvent.kind}")
                                                    nostrRepository.saveNostrEvent(
                                                        nostrEvent = nostrEvent,
                                                        synchronizeNostrEventRequest,
                                                        synchronizationRelayURLs = listOf(synchronizeNostrEventRequest.relayURL),
                                                        activeKeyPair = keyPair
                                                        // TODO: + Relays.eventPublishRelaySet.map { normalizedRelayUrl -> normalizedRelayUrl.url }
                                                    )
                                                    followSignInHop(nostrEvent, synchronizeNostrEventRequest)
                                                } catch (e: CancellationException) {
                                                    throw e
                                                } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                                                    throw e
                                                } catch (t: Throwable) {
                                                    if (isPermanentPerEventSyncFailure(t)) {
                                                        logger.w("Skipping permanently unprocessable sync event id=${nostrEvent.id.take(8)}… kind=${nostrEvent.kind} for request ${synchronizeNostrEventRequest.id.take(16)}…: ${t.message}")
                                                    } else {
                                                        handlerFailureSignal.complete(Unit)
                                                        logger.e("Failed to handle sync EventMessage", t)
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    is NostrIncomingMessage.EventsMessage -> {
                                        nostrIncomingMessage.nostrEvents.mapTo(received) { it.createdAt.epochSeconds }
                                        inFlightEventJobs.removeAll { it.isCompleted }
                                        inFlightEventJobs += launch(Dispatchers.IO) {
                                            logger.d("Import messages: count=${nostrIncomingMessage.nostrEvents.size}")
                                            nostrIncomingMessage.nostrEvents.forEach { nostrEvent ->
                                                try {
                                                    nostrRepository.saveNostrEvent(
                                                        nostrEvent = nostrEvent,
                                                        synchronizeNostrEventRequest,
                                                        synchronizationRelayURLs = listOf(synchronizeNostrEventRequest.relayURL),
                                                        activeKeyPair = keyPair
                                                        // TODO: + Relays.eventPublishRelaySet.map { normalizedRelayUrl -> normalizedRelayUrl.url }
                                                    )
                                                    followSignInHop(nostrEvent, synchronizeNostrEventRequest)
                                                } catch (e: CancellationException) {
                                                    throw e
                                                } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                                                    throw e
                                                } catch (t: Throwable) {
                                                    if (isPermanentPerEventSyncFailure(t)) {
                                                        logger.w("Skipping permanently unprocessable sync event id=${nostrEvent.id.take(8)}… kind=${nostrEvent.kind} for request ${synchronizeNostrEventRequest.id.take(16)}…: ${t.message}")
                                                    } else {
                                                        handlerFailureSignal.complete(Unit)
                                                        logger.e("Failed to handle sync EventsMessage", t)
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    is NostrIncomingMessage.EoseMessage -> {
                                        logger.d("Sync request has been successfully processed (${synchronizeNostrEventRequest.relayURL}): $nostrIncomingMessage")
                                        // EOSE ends the flow (completeOnSubscriptionEnd);
                                        // the finally below sends the CLOSE.
                                    }
                                    is NostrIncomingMessage.ClosedMessage -> {
                                        // The relay ended the subscription on its side (auth
                                        // required, rate limit, unsupported filter): no EOSE
                                        // will follow. Previously CLOSED was not even parsed, so
                                        // the reason was invisible. (`return@collect` only ends
                                        // handling of this message — same as the EOSE branch.)
                                        logger.w("Relay closed sync subscription (${synchronizeNostrEventRequest.relayURL}): ${nostrIncomingMessage.message}")
                                        return@collect
                                    }
                                    else -> {
                                        logger.d("Unhandled message ${synchronizeNostrEventRequest.relayURL}: $nostrIncomingMessage")
                                    }
                                }
                            }
                            }
                            }
                        } catch (e: CancellationException) {
                            interruptedByCancellation = true
                            throw e
                        } catch (e: Throwable) {
                            logger.e("Failed to sync", e)
                        } finally {
                            // Close on every exit, not just the EOSE branch. A
                            // subscription the relay never terminates would otherwise
                            // hold a slot on both sides for the life of the app.
                            // NonCancellable so a cancelled pump still says goodbye.
                            withContext(NonCancellable) {
                                if (subscriptionOpened) {
                                    runCatching {
                                        relaysSocketManager.closeQuery(
                                            CloseCmd(subId = synchronizeNostrEventRequest.id),
                                            synchronizeNostrEventRequest.relayURL
                                        )
                                    }
                                }
                                val allHandlersSettled = runCatching {
                                    inFlightEventJobs.joinAll()
                                    !handlerFailureSignal.isCompleted && inFlightEventJobs.none { it.isCancelled }
                                }.getOrDefault(false)
                                // And write down that the relay has finished, on every exit
                                // too. Before this a request that got EOSE with nothing stayed
                                // at `sent` for good, and "still searching" and "searched,
                                // found nothing" were the same row -- which is why the screen
                                // waiting on a sign-in sync could never say the second thing.
                                // Conditional on `sent` in the DAO: an event handler that has
                                // already moved the row to `processed` wins.
                                if (subscriptionOpened && !interruptedByCancellation && allHandlersSettled) {
                                    syncRequestFailureMutex.withLock {
                                        syncRequestFailureCounts.remove(synchronizeNostrEventRequest.id)
                                    }
                                    ReqPageSettlement.settle(nostrRepository, synchronizeNostrEventRequest, received)
                                } else if (interruptedByCancellation) {
                                    runCatching {
                                        nostrRepository.resetSentSynchronizeNostrEventRequestToPending(synchronizeNostrEventRequest)
                                    }.onFailure { logger.e("Failed to reset interrupted sync request", it) }
                                } else {
                                    val maxRetries = maxSyncRequestRetriesForTest ?: DEFAULT_MAX_SYNC_REQUEST_RETRIES
                                    val attempts = syncRequestFailureMutex.withLock {
                                        (syncRequestFailureCounts[synchronizeNostrEventRequest.id] ?: 0) + 1
                                    }
                                    if (attempts >= maxRetries) {
                                        logger.w("Sync request ${synchronizeNostrEventRequest.id.take(16)}… exhausted $attempts attempt(s); marking failed")
                                        val markedFailed = try {
                                            nostrRepository.synchronizeNostrEventRequestFailed(synchronizeNostrEventRequest)
                                            true
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (t: Throwable) {
                                            logger.e("Failed to mark sync request failed", t)
                                            false
                                        }
                                        if (markedFailed) {
                                            syncRequestFailureMutex.withLock {
                                                syncRequestFailureCounts.remove(synchronizeNostrEventRequest.id)
                                            }
                                        } else {
                                            syncRequestFailureMutex.withLock {
                                                syncRequestFailureCounts[synchronizeNostrEventRequest.id] = attempts
                                            }
                                            try {
                                                nostrRepository.resetSentSynchronizeNostrEventRequestToPending(synchronizeNostrEventRequest)
                                            } catch (e: CancellationException) {
                                                throw e
                                            } catch (t: Throwable) {
                                                logger.e("Failed to reset sync request after failed mark", t)
                                            }
                                        }
                                    } else {
                                        syncRequestFailureMutex.withLock {
                                            syncRequestFailureCounts[synchronizeNostrEventRequest.id] = attempts
                                        }
                                        try {
                                            nostrRepository.resetSentSynchronizeNostrEventRequestToPending(synchronizeNostrEventRequest)
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (t: Throwable) {
                                            logger.e("Failed to reset failed sync request", t)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Sign-in syncs this session has already followed a hop for, by account. Every
     * bootstrap relay that holds the user's kind 10002 answers with it, and one hop per
     * account is enough.
     */
    private val signInHopsFollowed = mutableSetOf<Long>()
    private val signInHopsMutex = Mutex()

    /**
     * The one hop the sign-in sync follows. A level-0 request that brings back the user's
     * own kind 10002 is asked again, at level 1, at the relays that list says they write
     * to, less the bootstrap set already asked. That is the outbox model doing what it is
     * for: the indexers know *where* the user publishes, and the user's own relays are
     * where the rest of their lists are authoritative. One hop only -- a level-1 request
     * never re-enters here -- because past the user's own relays lies the feed, not the
     * profile.
     */
    private suspend fun followSignInHop(
        nostrEvent: mobi.giza.compose.database.model.NostrEvent,
        request: mobi.giza.compose.database.model.SynchronizeNostrEventRequest,
    ) {
        if (request.purpose != SignInSync.PURPOSE || request.level != 0) return
        if (nostrEvent.kind != AdvertisedRelayListEvent.KIND) return
        val unsignedNostrEventId = request.unsignedNostrEventId ?: return
        val author = request.synchronizationFilters.firstOrNull()?.authors?.firstOrNull() ?: return
        if (!nostrEvent.pubKey.equals(author, ignoreCase = true)) return

        val relays = SignInSync.writeRelaysOf(nostrEvent.tags, alreadyAsked = SignInSync.bootstrapRelays)
        if (relays.isEmpty()) return
        val isFirst = signInHopsMutex.withLock { signInHopsFollowed.add(unsignedNostrEventId) }
        if (!isFirst) return

        logger.i { "Following the sign-in relay list of $author to ${relays.size} relay(s)" }
        nostrRepository.queueSynchronizeNostrEvent(
            SignInSync.requests(unsignedNostrEventId, author, relays, level = 1)
        )
    }

    private suspend fun observePendingNegentropySynchronizeRequests(
        keyPair: KeyPair
    ): Unit = coroutineScope {
        logger.i { "observePendingNegentropySynchronizeRequests" }

        nostrRepository.observePendingNegentropySynchronizeRequests(keyPair.pubKey.toHexKey()).distinctUntilChanged().collect { negentropySynchronizeRequestOrNull ->
                negentropySynchronizeRequestOrNull?.let { negentropySynchronizeRequest ->
                  guardPump("negentropy request ${negentropySynchronizeRequest.id}") {
                    mutex.withLock {
                        logger.i("negentropySynchronizeRequest: $negentropySynchronizeRequest")

                        val events = nostrRepository.getNegentropicNostrFeedIds(
                            arrayOf(
                                negentropySynchronizeRequest.synchronizationFilter
                            ),
                            applyLimits = false
                        )
                        logger.d("Events: ${events.size}")

                        // The vector is built before the request leaves "pending", and building it
                        // can throw (a malformed id, a duplicate). The pending queue is a single
                        // oldest-row-first observation, so a row that throws here and never
                        // changes status is never retried AND blocks every negentropy request
                        // behind it for the life of the process. Claim the row either way.
                        val negentropy = runCatching { events.toNegentropy() }
                            .onFailure { error ->
                                logger.e("Failed to build the negentropy vector for ${negentropySynchronizeRequest.id}", error)
                                nostrRepository.negentropySynchronizeRequestProcessed(negentropySynchronizeRequest)
                            }
                            .getOrNull() ?: return@withLock

                        val negOpenCmd = NegOpenCmd(
                            subId = negentropySynchronizeRequest.uuid,
                            filter = Filter(
                                ids = negentropySynchronizeRequest.synchronizationFilter.ids?.toList(),
                                authors = negentropySynchronizeRequest.synchronizationFilter.authors?.toList(),
                                kinds = negentropySynchronizeRequest.synchronizationFilter.kinds?.toList(),
                                tags = negentropySynchronizeRequest.synchronizationFilter.tags,
                                tagsAll = negentropySynchronizeRequest.synchronizationFilter.tagsAll,
                                since = negentropySynchronizeRequest.synchronizationFilter.since?.epochSeconds,
                                until = negentropySynchronizeRequest.synchronizationFilter.until?.epochSeconds,
                                limit = null, // We don't do limits when performing negentropy...
                                search = negentropySynchronizeRequest.synchronizationFilter.search
                            ),
                            initialMessage = negentropy.initiate().toHexString()
                        )
                        logger.d("negOpenCmd: ${negOpenCmd.initialMessage}")

                        // The ids we hold, for deciding which of the relay's "you have what I
                        // don't" answers we can actually broadcast. A set, because reconcile() can
                        // report thousands of them and this used to be a list scan per id — and
                        // taken here rather than inside the coroutine below so that a long
                        // exchange does not keep every loaded event (content and all) alive for
                        // its whole life.
                        val localEventIds = events.mapTo(HashSet(events.size)) { it.id }

                        // A crowded second's exchange is settled by how it ended (NegentropySettlement).
                        // What it is after is fetched by the ID REQs it queues, which the REQ pump
                        // keeps; an event a relay sends on the exchange itself -- NIP-77 has none --
                        // is left for those, so settling never waits on a save that can fail quietly.
                        val sameSecond = negentropySynchronizeRequest.purpose == GroupBackfill.SAME_SECOND_PURPOSE
                        // Built before the claim and started after it, so it is in [liveSameSecond]
                        // the moment its row reads `sent`.
                        val exchange = launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                          beforeSubscriptionSlotForTest?.invoke(negentropySynchronizeRequest)
                          subscriptionSlots.withPermit {
                            val negCloseCmd = NegCloseCmd(
                                subId = negentropySynchronizeRequest.uuid,
                            )
                            // Reconciliation is incremental: each round resolves some ranges into
                            // ids and splits the rest. Accumulate across rounds and act once, at
                            // the end — acting per round would queue a REQ per round for ids that
                            // later rounds are still discovering.
                            val needIds = LinkedHashSet<String>()
                            val sendIds = LinkedHashSet<String>()
                            var rounds = 0
                            var reconciliationOver = false
                            // How the exchange ended, for the requests that are settled by it
                            // (NegentropySettlement). Anything not set below was cut off.
                            var outcome = NegentropySettlement.Outcome.INTERRUPTED
                            suspend fun save(nostrEvent: mobi.giza.compose.database.model.NostrEvent) {
                                if (sameSecond) {
                                    logger.w("Relay ${negentropySynchronizeRequest.relayURL} sent an event on a negentropy exchange; the ID fetches will get it")
                                    return
                                }
                                nostrRepository.saveNostrEvent(
                                    nostrEvent = nostrEvent,
                                    negentropySynchronizeRequest,
                                    synchronizationRelayURLs = listOf(negentropySynchronizeRequest.relayURL),
                                    activeKeyPair = keyPair
                                    // TODO: + Relays.eventPublishRelaySet.map { normalizedRelayUrl -> normalizedRelayUrl.url }
                                )
                            }

                            try {
                                withTimeout(SUBSCRIPTION_TIMEOUT) {
                                relaysSocketManager.negentropySync(
                                    negOpenCmd,
                                    negentropySynchronizeRequest.relayURL
                                ).transformWhile { message ->
                                    // The collector below runs inside this emit, so by the time
                                    // the predicate is read it has already recorded whether the
                                    // exchange finished. Without this the flow would only end on
                                    // EOSE/CLOSED/NEG-ERR, and a relay owes us none of those once
                                    // reconciliation completes.
                                    emit(message)
                                    !reconciliationOver
                                }.collect { nostrIncomingMessage ->
                                    when (nostrIncomingMessage) {
                                        is NostrIncomingMessage.EventMessage -> {
                                            launch(Dispatchers.IO) {
                                                logger.d("Import message: id=${nostrIncomingMessage.nostrEvent?.id?.take(8)}… kind=${nostrIncomingMessage.nostrEvent?.kind}")
                                                nostrIncomingMessage.nostrEvent?.let { save(it) }
                                            }
                                        }
                                        is NostrIncomingMessage.EventsMessage -> {
                                            logger.d("Import messages: count=${nostrIncomingMessage.nostrEvents.size}")

                                            nostrIncomingMessage.nostrEvents.forEach { nostrEvent -> save(nostrEvent) }
                                        }
                                        is NostrIncomingMessage.EoseMessage -> {
                                            logger.d("Sync request has been successfully processed (${negentropySynchronizeRequest.relayURL}): $nostrIncomingMessage")

                                            return@collect
                                        }
                                        is NostrIncomingMessage.NegentropyError -> {
                                            logger.d("Negentropy Error (need to synchronize like normal): ${nostrIncomingMessage.negentropyReason}")

                                            // TODO: Don't schedule a sync when on mobile internet.
                                            outcome = NegentropySettlement.Outcome.REFUSED
                                            fallBackToReq(negentropySynchronizeRequest)
                                            return@collect
                                        }
                                        is NostrIncomingMessage.NegentropyMessage -> {
                                            rounds++
                                            logger.d("NegentropyMessage (round $rounds): ${nostrIncomingMessage.negentropyMessage}")

                                            val result = negentropy.reconcile(
                                                nostrIncomingMessage.negentropyMessage.hexToByteArray()
                                            )
                                            result.needIds.mapTo(needIds) { it.toHexString() }
                                            result.sendIds.mapTo(sendIds) { it.toHexString() }
                                            logger.d("Round $rounds: +${result.needIds.size} need, +${result.sendIds.size} send")

                                            val nextMessage = result.msg
                                            // A null message is the library saying "nothing left
                                            // to ask about" — that, not the arrival of the first
                                            // NEG-MSG, is where an exchange is over. The round cap
                                            // is a backstop against a peer that keeps splitting
                                            // ranges forever; reconciliation halves the search
                                            // space each round, so a healthy one is far shorter.
                                            if (nextMessage == null || rounds >= MAX_NEGENTROPY_ROUNDS) {
                                                if (nextMessage == null) {
                                                    outcome = NegentropySettlement.Outcome.SETTLED
                                                } else {
                                                    logger.w("Negentropy with ${negentropySynchronizeRequest.relayURL} did not settle in $MAX_NEGENTROPY_ROUNDS rounds; using what reconciled so far")
                                                }
                                                reconciliationOver = true
                                                return@collect
                                            }

                                            relaysSocketManager.sendNegentropyMessage(
                                                NegMsgCmd(
                                                    subId = negentropySynchronizeRequest.uuid,
                                                    message = nextMessage.toHexString(),
                                                ),
                                                negentropySynchronizeRequest.relayURL
                                            )
                                            return@collect
                                        }
                                        is NostrIncomingMessage.ClosedMessage -> {
                                            // Relay refused or ended the NEG subscription (no
                                            // NIP-77 support, auth required, rate limit). No
                                            // NEG-MSG will follow, so fall back to a plain REQ
                                            // rather than leaving the request silently unserved.
                                            // (`return@collect` ends handling of this message,
                                            // matching the EOSE and NEG-ERR branches.)
                                            logger.w("Relay closed negentropy subscription (${negentropySynchronizeRequest.relayURL}): ${nostrIncomingMessage.message}")
                                            // Falling back to a plain REQ is right when the
                                            // relay cannot serve negentropy, and wrong when it
                                            // is telling us to ease off: answering back-pressure
                                            // by opening another subscription is what turned one
                                            // refusal into a flood of them.
                                            if (isRelayBackPressure(nostrIncomingMessage.message)) {
                                                logger.w("Relay ${negentropySynchronizeRequest.relayURL} is rate limiting; not retrying this request")
                                            } else {
                                                outcome = NegentropySettlement.Outcome.REFUSED
                                                fallBackToReq(negentropySynchronizeRequest)
                                            }
                                            return@collect
                                        }
                                        is NostrIncomingMessage.NoticeMessage -> {
                                            logger.d("Notice message ${negentropySynchronizeRequest.relayURL}: $nostrIncomingMessage")
                                            // A NOTICE carries its text in `message`; it used to
                                            // be read out of `subscriptionId`, which NIP-01
                                            // NOTICEs do not have, so this fallback never fired.
                                            // Kept narrow on purpose: a NOTICE has no
                                            // subscription id, so it is delivered to EVERY live
                                            // collector on this socket — a loose match would fan
                                            // one notice out into a REQ fallback per collector.
                                            if (nostrIncomingMessage.message?.contains("negentropy disabled", ignoreCase = true) == true) {
                                                outcome = NegentropySettlement.Outcome.REFUSED
                                                fallBackToReq(negentropySynchronizeRequest)
                                            }
                                        }
                                        else -> {
                                            logger.d("Unhandled message ${negentropySynchronizeRequest.relayURL}: $nostrIncomingMessage")
                                        }
                                    }
                                }
                                }
                                logger.d("Queried Sync")
                            } catch (e: Throwable) {
                                logger.e("Failed to sync", e)
                            } finally {
                                // Close on every exit. The EOSE and NEG-MSG branches used
                                // to do this by hand while CLOSED and NEG-ERR did not, so a
                                // subscription leaked every time a relay refused one —
                                // exactly the case that needs the slot back most.
                                withContext(NonCancellable) {
                                    runCatching {
                                        relaysSocketManager.closeNegentropySync(
                                            negCloseCmd,
                                            negentropySynchronizeRequest.relayURL
                                        )
                                    }
                                }
                            }

                            // Outside the try, and NonCancellable, so a session that timed out or
                            // was cancelled mid-exchange still acts on what it did reconcile
                            // instead of throwing the rounds it paid for away.
                            withContext(NonCancellable) {
                                val followUpsQueued = try {
                                    applyReconciliation(
                                        negentropySynchronizeRequest = negentropySynchronizeRequest,
                                        needIds = needIds,
                                        sendIds = sendIds,
                                        localEventIds = localEventIds,
                                    )
                                    true
                                } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                                    throw e
                                } catch (t: Throwable) {
                                    logger.e("Failed to schedule reconciliation follow-ups", t)
                                    false
                                }
                                // After the follow-ups, so a request is not settled with its fetches
                                // unqueued. One left unsettled -- cut off, or its settling failed --
                                // stays `sent`, and the sweep puts it back.
                                try {
                                    NegentropySettlement.settle(nostrRepository, negentropySynchronizeRequest, outcome, followUpsQueued)
                                } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                                    throw e
                                } catch (t: Throwable) {
                                    logger.e("Failed to settle negentropy request ${negentropySynchronizeRequest.id}", t)
                                }
                            }
                          }
                        }
                        // A crowded second is live from before its claim until its exchange's job is
                        // done, however that ends -- cancelled before it ever started included -- so
                        // the sweep never puts it back under an exchange still waiting for a slot.
                        if (sameSecond) {
                            val id = negentropySynchronizeRequest.id
                            liveSameSecond.update { live -> live + (id to (live[id] ?: 0) + 1) }
                            exchange.invokeOnCompletion {
                                liveSameSecond.update { live ->
                                    val left = (live[id] ?: 0) - 1
                                    if (left > 0) live + (id to left) else live - id
                                }
                                afterSameSecondExchangeForTest?.invoke(negentropySynchronizeRequest.uuid)
                            }
                        }
                        try {
                            nostrRepository.negentropySynchronizeRequestProcessed(negentropySynchronizeRequest)
                        } catch (t: Throwable) {
                            exchange.cancel()
                            throw t
                        }
                        exchange.start()

                        logger.i("After launch")
                    }
                    logger.i("Lock released")
                }
            }
        }
    }

    /**
     * Loads the local set into a sealed negentropy vector.
     *
     * `StorageVector` rejects an id that is not 32 bytes and, on seal, a duplicate item — either
     * throws out of the whole request — so the set is filtered and de-duplicated on the way in.
     * A row the vector cannot hold is a row this device cannot reconcile; dropping it costs one
     * event's worth of extra transfer, where letting it through costs the entire sync.
     */
    private fun List<mobi.giza.compose.database.model.NostrEvent>.toNegentropy(): Negentropy {
        val storage = StorageVector()
        val seen = HashSet<String>(size)

        forEach { event ->
            if (event.id.length != NOSTR_EVENT_ID_HEX_LENGTH || !event.id.all { it.isHex() }) {
                logger.w("Skipping event with an id negentropy cannot index: ${event.id}")
                return@forEach
            }
            if (!seen.add(event.id)) return@forEach

            // Nostr timestamps — and therefore every timestamp a relay puts in its own
            // negentropy vector — are in SECONDS. Feeding milliseconds here sorted every local
            // item ~1000x past every remote one, so the fingerprint bounds could never match and
            // reconciliation degenerated into a full ID transfer.
            storage.insert(
                timestamp = event.createdAt.epochSeconds,
                idHex = event.id
            )
        }
        storage.seal()

        return Negentropy(storage)
    }

    private fun Char.isHex() = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    /** Puts back the crowded seconds unmoved since [olderThan], but for those an exchange of this process holds. */
    internal suspend fun requeueStaleSameSecond(olderThan: kotlin.time.Instant): Int =
        nostrRepository.requeueStaleNegentropySynchronizeRequests(
            GroupBackfill.SAME_SECOND_PURPOSE,
            olderThan = olderThan,
            excluding = liveSameSecond.value.keys,
        )

    /**
     * Puts a crowded second's reconciliation back to pending once it has sat neither pending nor
     * settled for longer than any exchange lasts (NegentropySettlement). It is the only record of the
     * events past a relay's cap in that second, so recovery reads it from the row, whatever left it
     * there -- a timeout, a dropped socket, a worker cancelled before it ran, a settling write that
     * failed -- rather than from anything held in memory that the same failure could take with it.
     *
     * Every [SAME_SECOND_SWEEP_INTERVAL] while an identity is active, besides the sweep at startup. A
     * relay that keeps timing out is asked again at that pace, no faster; one that refuses is
     * settled as unresolved, and not asked again.
     */
    private suspend fun sweepStaleSameSecondReconciliations() {
        while (currentCoroutineContext().isActive) {
            delay(SAME_SECOND_SWEEP_INTERVAL)
            try {
                val requeued = requeueStaleSameSecond(olderThan = kotlin.time.Clock.System.now() - SAME_SECOND_STALE_AFTER)
                if (requeued > 0) logger.i("Reconciling $requeued crowded second(s) again")
            } catch (e: CancellationException) {
                throw e
            } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                throw e
            } catch (t: Throwable) {
                logger.e("Failed to sweep stale crowded-second reconciliations", t)
            }
        }
    }

    /**
     * What a negentropy request becomes when the relay will not reconcile: a plain REQ.
     *
     * For group events that REQ pages backwards from now to a watermark, because a relay caps a
     * query's results and a single REQ would hand back the same newest window the live subscription
     * already has. Group events used to get no fallback at all, which on a relay without NIP-77 left
     * a member away for long enough without any of the older ones -- see [GroupBackfill] (Curare's F5).
     */
    private suspend fun fallBackToReq(
        negentropySynchronizeRequest: mobi.giza.compose.database.model.NegentropySynchronizeRequest
    ) {
        if (negentropySynchronizeRequest.purpose == GroupBackfill.SAME_SECOND_PURPOSE) {
            // One second's group events, more than a REQ returns at once. A REQ for that second hands
            // back the same capped set the page that queued this already had, and the history under
            // it is paged regardless, so there is nothing to fall back to. The request is kept as
            // unresolved (NegentropySettlement), which says so.
            logger.w(
                "Relay ${negentropySynchronizeRequest.relayURL} will not reconcile the second at " +
                    "${negentropySynchronizeRequest.synchronizationFilter.until}; group events of that " +
                    "second past what one REQ returns stay unfetched from it, kept as unresolved"
            )
            return
        }
        val fallback = if (negentropySynchronizeRequest.purpose == GroupBackfill.RESYNC_PURPOSE) {
            // Asked for by hand, to find what a backfill missed -- so no watermark: the watermark is
            // exactly what an interrupted backfill leaves set too high.
            logger.i(
                "Relay ${negentropySynchronizeRequest.relayURL} will not reconcile a resync; " +
                    "paging the room's whole history"
            )
            GroupBackfill.firstPage(negentropySynchronizeRequest, watermark = null)
        } else if (negentropySynchronizeRequest.purpose == GroupBackfill.RECONCILE_PURPOSE) {
            val savedBefore = GroupBackfill.savedBefore(negentropySynchronizeRequest)
            val watermark = GroupBackfill.watermark(
                GroupBackfill.groupIdsOf(negentropySynchronizeRequest).map { groupId ->
                    nostrRepository.newestGroupEventCreatedAt(groupId, savedBefore)
                }
            )
            logger.i(
                "Relay ${negentropySynchronizeRequest.relayURL} will not reconcile group events; " +
                    "paging them back to ${watermark ?: "the beginning"}"
            )
            GroupBackfill.firstPage(negentropySynchronizeRequest, watermark)
        } else {
            negentropySynchronizeRequest.toSynchronizeNostrEventRequest()
        }

        // If absent: a group fallback's first page is keyed on this request, and one exchange can fall back twice.
        nostrRepository.queueSynchronizeNostrEventIfAbsent(listOf(fallback))
    }

    /**
     * Turns a finished reconciliation into work: fetch what only the relay has, offer what only
     * we have.
     */
    private suspend fun applyReconciliation(
        negentropySynchronizeRequest: mobi.giza.compose.database.model.NegentropySynchronizeRequest,
        needIds: Set<String>,
        sendIds: Set<String>,
        localEventIds: Set<String>,
    ) {
        logger.d("Reconciled with ${negentropySynchronizeRequest.relayURL}: ${needIds.size} to fetch, ${sendIds.size} to offer")

        if (needIds.isNotEmpty()) {
            // One REQ per chunk. A first sync can need thousands of ids, and relays cap the
            // length of a filter's `ids` array — a single oversized REQ is answered with a
            // CLOSED (or silently truncated), which loses every id past the cap.
            nostrRepository.queueSynchronizeNostrEvent(fetchesFor(negentropySynchronizeRequest, needIds))
        }

        // Only offer events we actually hold. `sendIds` is what the relay is missing relative to
        // our vector, so everything in it should be local — the guard is against a peer that
        // echoes ids we never sent.
        val broadcastNostrEventRequests = sendIds.filter { it in localEventIds }.map { sendId ->
            BroadcastNostrEventRequest(
                nostrEventId = sendId,
                relayURL = negentropySynchronizeRequest.relayURL
            )
        }
        logger.d("broadcastNostrEventRequests: ${broadcastNostrEventRequests.size}")

        if (broadcastNostrEventRequests.isNotEmpty()) {
            nostrRepository.rescheduleBroadcastNostrEventRequests(
                broadcastNostrEventRequests
            )
        }
    }

    private data class BroadcastDispatchSlot(
        val requestId: Long,
        val relayKey: String,
        val usedDisconnectedBudget: Boolean,
    )

    private data class PendingBroadcastSnapshot(
        val generation: Long,
        val heads: List<LocalBroadcastNostrEventRequest>,
    )

    private fun canonicalBroadcastRelayKey(relayURL: String): String =
        normalizedRelayComparisonKey(relayURL).ifEmpty { relayURL.trim().lowercase() }

    private fun connectedNormalizedRelayKeys(): Set<String> =
        relaysSocketManager.userRelayPoolStatus.value.entries
            .asSequence()
            .filter { it.value }
            .map { canonicalBroadcastRelayKey(it.key) }
            .filterTo(HashSet()) { it.isNotEmpty() }

    @OptIn(FlowPreview::class)
    private suspend fun observePendingBroadcastNostrEventRequests(
        keyPair: KeyPair
    ): Unit = coroutineScope {
        logger.i { "observePendingBroadcastNostrEventRequests" }
        val pumpScope = this

        val dispatchMutex = Mutex()
        var totalInFlight = 0
        var disconnectedInFlight = 0
        val inFlightByRelay = mutableMapOf<String, Int>()
        val inFlightRequestIds = mutableSetOf<Long>()
        val claimedGenerationById = mutableMapOf<Long, Long>()

        val latestSnapshot = MutableStateFlow(PendingBroadcastSnapshot(0L, emptyList()))
        val wakeups = Channel<Unit>(Channel.CONFLATED)

        suspend fun releaseSlot(slot: BroadcastDispatchSlot) {
            dispatchMutex.withLock {
                if (inFlightRequestIds.remove(slot.requestId)) {
                    totalInFlight = (totalInFlight - 1).coerceAtLeast(0)
                    if (slot.usedDisconnectedBudget) {
                        disconnectedInFlight = (disconnectedInFlight - 1).coerceAtLeast(0)
                    }
                    val remainingForRelay = (inFlightByRelay[slot.relayKey] ?: 1) - 1
                    if (remainingForRelay <= 0) {
                        inFlightByRelay.remove(slot.relayKey)
                    } else {
                        inFlightByRelay[slot.relayKey] = remainingForRelay
                    }
                }
            }
        }

        val sourceJob = launch {
            var generation = 0L
            // Nothing else drains this table, so a read that throws once must not end the pump: on
            // Curare's desktop run it did, and every event the device queued afterwards sat
            // unpublished (its F8). Re-subscribing re-reads the heads.
            nostrRepository.observePendingBroadcastHeadPerRelay()
                .retryWhen { cause, attempt ->
                    if (cause is CancellationException || cause is mobi.giza.compose.security.DatabaseStateRollbackException) return@retryWhen false
                    logger.e("Broadcast queue read failed (attempt ${attempt + 1}); reading it again", cause)
                    delay(BROADCAST_QUEUE_RETRY_DELAY)
                    true
                }
                .collect { heads ->
                latestSnapshot.value = PendingBroadcastSnapshot(++generation, heads)
                wakeups.trySend(Unit)
            }
        }

        val connectivityJob = launch {
            relaysSocketManager.userRelayPoolStatus
                .map { statusByUrl ->
                    statusByUrl.entries
                        .asSequence()
                        .filter { it.value }
                        .map { canonicalBroadcastRelayKey(it.key) }
                        .filterTo(HashSet()) { it.isNotEmpty() }
                }
                .distinctUntilChanged()
                .collect {
                    wakeups.trySend(Unit)
                }
        }

        try {
            for (ignored in wakeups) {
                val snapshot = latestSnapshot.value
                dispatchMutex.withLock {
                    val activeHeadIds = snapshot.heads.mapTo(HashSet(snapshot.heads.size)) {
                        it.broadcastNostrEventRequest.id
                    }
                    claimedGenerationById.keys.retainAll(activeHeadIds)
                }
                if (snapshot.heads.isEmpty()) continue

                val connectedKeys = connectedNormalizedRelayKeys()
                val disconnectedCap = maxConcurrentPublishes - reservedConnectedPublishSlots
                val orderedHeads = snapshot.heads.sortedWith(
                    compareBy<LocalBroadcastNostrEventRequest>(
                        { if (canonicalBroadcastRelayKey(it.broadcastNostrEventRequest.relayURL) in connectedKeys) 0 else 1 },
                        { it.broadcastNostrEventRequest.createdAt },
                        { it.broadcastNostrEventRequest.id },
                    )
                )

                for (localRequest in orderedHeads) {
                    val req = localRequest.broadcastNostrEventRequest
                    // A request read without its event waits for it: the head query re-runs when the
                    // event lands. Claiming it now would mark it processing with nothing to publish.
                    if (localRequest.nostrEvent == null) {
                        logger.w { "Broadcast request ${req.id} has no event yet; waiting for it" }
                        continue
                    }
                    val relayKey = canonicalBroadcastRelayKey(req.relayURL)
                    val isConnected = relayKey in connectedKeys
                    val relayLimit = if (isConnected) {
                        maxConcurrentPublishesPerConnectedRelay
                    } else {
                        maxConcurrentPublishesPerDisconnectedRelay
                    }

                    val slot = dispatchMutex.withLock {
                        if (req.id in inFlightRequestIds) return@withLock null
                        if (claimedGenerationById[req.id] == snapshot.generation) return@withLock null
                        if (totalInFlight >= maxConcurrentPublishes) return@withLock null
                        if ((inFlightByRelay[relayKey] ?: 0) >= relayLimit) return@withLock null
                        if (!isConnected && disconnectedInFlight >= disconnectedCap) return@withLock null

                        inFlightRequestIds.add(req.id)
                        totalInFlight += 1
                        inFlightByRelay[relayKey] = (inFlightByRelay[relayKey] ?: 0) + 1
                        val usedDisconnectedBudget = !isConnected
                        if (usedDisconnectedBudget) {
                            disconnectedInFlight += 1
                        }
                        BroadcastDispatchSlot(
                            requestId = req.id,
                            relayKey = relayKey,
                            usedDisconnectedBudget = usedDisconnectedBudget,
                        )
                    } ?: continue

                    var workerLaunched = false
                    val claimOutcome = try {
                        withContext(NonCancellable) {
                            if (!pumpScope.isActive) {
                                releaseSlot(slot)
                                return@withContext null
                            }
                            val claimed = nostrRepository.claimPendingBroadcastRequest(req)
                            dispatchMutex.withLock {
                                claimedGenerationById[req.id] = snapshot.generation
                            }
                            if (!claimed) {
                                releaseSlot(slot)
                                return@withContext false
                            }
                            if (!pumpScope.isActive) {
                                // Claim committed before pump cancellation; revert to pending so a
                                // replacement identity pump can send it without awaiting process restart.
                                runCatching {
                                    nostrRepository.broadcastProcessed(req, BroadcastStatus.PENDING)
                                }.onFailure { restoreError ->
                                    logger.e("Failed to restore cancelled broadcast request ${req.id} to pending", restoreError)
                                }
                                releaseSlot(slot)
                                return@withContext null
                            }
                            logger.d("localBroadcastNostrEventRequest: $localRequest")
                            workerLaunched = true
                            pumpScope.launch(Dispatchers.IO, start = CoroutineStart.ATOMIC) {
                                try {
                                    executeBroadcastPublish(localRequest)
                                } finally {
                                    withContext(NonCancellable) {
                                        releaseSlot(slot)
                                        wakeups.trySend(Unit)
                                    }
                                }
                            }
                            true
                        }
                    } catch (e: CancellationException) {
                        if (!workerLaunched) {
                            withContext(NonCancellable) {
                                releaseSlot(slot)
                            }
                        }
                        throw e
                    } catch (e: Throwable) {
                        logger.e("Failed to claim broadcast request ${req.id}", e)
                        withContext(NonCancellable) {
                            releaseSlot(slot)
                        }
                        launch {
                            delay(250)
                            wakeups.trySend(Unit)
                        }
                        continue
                    }

                    if (claimOutcome == null) {
                        throw CancellationException("Broadcast pump cancelled during claim handoff")
                    }
                    if (!claimOutcome) {
                        continue
                    }
                }
            }
        } finally {
            connectivityJob.cancel()
            sourceJob.cancel()
        }
    }

    @OptIn(FlowPreview::class)
    private suspend fun executeBroadcastPublish(
        localBroadcastNostrEventRequest: LocalBroadcastNostrEventRequest,
    ) {
        // Every publish MUST reach a terminal status. The row was flipped to
        // "processing" before we got here, and the navigation gate parks the user
        // on "announcing your profile" while a broadcast is pending/processing —
        // so a publish that neither completes nor throws would strand them there.
        // `.catch` only sees errors from the flow, not from the suspend call that
        // builds it, hence the outer try/catch and the outer timeout.
        var registeredDeliveryReceiptJob: Job? = null
        var registeredLinkPreviewJob: Job? = null
        try {
            val request = localBroadcastNostrEventRequest.broadcastNostrEventRequest
            // The pump claims only heads read with their event (Curare's F8), so this is a backstop:
            // a claimed row with nothing to publish goes back to pending, to be read again with it.
            val nostrEvent = localBroadcastNostrEventRequest.nostrEvent ?: run {
                logger.w { "Broadcast request ${request.id} was claimed without its event; returning it to pending" }
                nostrRepository.broadcastProcessed(request, BroadcastStatus.PENDING)
                return
            }
            val publishJob = currentCoroutineContext().job
            if (!nostrRepository.registerDeliveryReceiptPublish(request.nostrEventId, publishJob)) {
                // A receipt queued before an offline period must not publish after its author opted
                // out while disconnected. Rejected is terminal, so a reconnect cannot retry it.
                nostrRepository.broadcastProcessed(
                    request,
                    BroadcastStatus.REJECTED,
                    reason = "Delivery receipts disabled",
                )
                return
            }
            registeredDeliveryReceiptJob = publishJob
            beforeLinkPreviewRegisterForTest?.invoke(request.id)
            if (!nostrRepository.registerLinkPreviewPublish(request.nostrEventId, publishJob, requestId = request.id)) {
                // A preview-bearing envelope sealed/encrypted before opt-out must not publish on reconnect.
                nostrRepository.markLinkPreviewBroadcastRevoked(request.nostrEventId)
                nostrRepository.broadcastProcessed(
                    request,
                    BroadcastStatus.REJECTED,
                    reason = "Link previews disabled",
                )
                return
            }
            registeredLinkPreviewJob = publishJob
            withTimeout(PUBLISH_ATTEMPT_TIMEOUT) {
                // Broadcast to the intended relay...
                relaysSocketManager.publishEvent(
                    nostrEvent,
                    setOf(
                        localBroadcastNostrEventRequest.broadcastNostrEventRequest.relayURL.toRelayDTO()
                    ),
                    wrapSocketSend = { doSend ->
                        nostrRepository.guardLinkPreviewSocketSend(
                            localBroadcastNostrEventRequest.broadcastNostrEventRequest.nostrEventId,
                            requestId = localBroadcastNostrEventRequest.broadcastNostrEventRequest.id,
                            send = doSend,
                        )
                    },
                ).timeout(RelayPool.PUBLISH_TIMEOUT.milliseconds)
                    // We publish to exactly ONE relay per request, so exactly one result
                    // is expected. `take(1)` completes the collection on that result —
                    // without it the underlying MutableSharedFlow never completes, the
                    // timeout keeps running, and 30s after a SUCCESSFUL publish the catch
                    // below would overwrite "published" with "failed".
                    .take(1)
                    .catch { e ->
                        // The request was flipped to "processing" before we got here, so
                        // an empty catch left it stranded in that status with nothing to
                        // observe it. Record the failure; the next sweep/launch retries it.
                        logger.e("Publish timed out/failed for ${localBroadcastNostrEventRequest.broadcastNostrEventRequest.nostrEventId} @ ${localBroadcastNostrEventRequest.broadcastNostrEventRequest.relayURL}", e)
                        nostrRepository.broadcastProcessed(
                            localBroadcastNostrEventRequest.broadcastNostrEventRequest,
                            "failed"
                        )
                    }.collect { nostrPublishResult ->
                        // A relay's answer decides the status, not merely whether
                        // there was an error: a refusal it will keep giving is
                        // "rejected" and is not retried, a `duplicate:` is the
                        // event being there already. See BroadcastStatus.
                        val status = if (nostrPublishResult.error is LinkPreviewRevokedException) {
                            BroadcastStatus.REJECTED
                        } else {
                            BroadcastStatus.of(nostrPublishResult.error)
                        }
                        val reason = if (nostrPublishResult.error is LinkPreviewRevokedException) {
                            nostrRepository.markLinkPreviewBroadcastRevoked(
                                localBroadcastNostrEventRequest.broadcastNostrEventRequest.nostrEventId
                            )
                            "Link previews disabled"
                        } else {
                            nostrPublishResult.error?.message
                        }
                        if (nostrPublishResult.error != null) {
                            logger.e("Error publishing note ($status): $nostrPublishResult")
                        } else {
                            logger.d("Nostr Publish Result: $nostrPublishResult")
                        }
                        nostrRepository.broadcastProcessed(
                            localBroadcastNostrEventRequest.broadcastNostrEventRequest,
                            status,
                            reason = reason,
                        )
                        if (status == BroadcastStatus.PUBLISHED || status == BroadcastStatus.REJECTED) {
                            failedBroadcastRetryMutex.withLock {
                                failedBroadcastRetryTracker.clear(localBroadcastNostrEventRequest.broadcastNostrEventRequest.id)
                            }
                        }
                    }
            }
        } catch (e: CancellationException) {
            // A withTimeout expiry is a CancellationException too, but only the
            // *outer* coroutine being cancelled should propagate.
            if (currentCoroutineContext().isActive) {
                logger.e("Publish did not complete for ${localBroadcastNostrEventRequest.broadcastNostrEventRequest.nostrEventId} @ ${localBroadcastNostrEventRequest.broadcastNostrEventRequest.relayURL}", e)
                nostrRepository.broadcastProcessed(
                    localBroadcastNostrEventRequest.broadcastNostrEventRequest,
                    "failed"
                )
            } else {
                // Worker was cancelled (e.g. identity switch) before publish finished; restore
                // `'processing'` -> `'pending'` so the replacement pump picks it up instead of
                // leaving it stranded until process restart.
                withContext(NonCancellable) {
                    runCatching {
                        nostrRepository.broadcastProcessed(
                            localBroadcastNostrEventRequest.broadcastNostrEventRequest,
                            BroadcastStatus.PENDING,
                        )
                    }.onFailure { restoreError ->
                        logger.e(
                            "Failed to restore cancelled broadcast request ${localBroadcastNostrEventRequest.broadcastNostrEventRequest.id} to pending",
                            restoreError,
                        )
                    }
                }
                throw e
            }
        } catch (e: Throwable) {
            logger.e("Publish failed for ${localBroadcastNostrEventRequest.broadcastNostrEventRequest.nostrEventId} @ ${localBroadcastNostrEventRequest.broadcastNostrEventRequest.relayURL}", e)
            nostrRepository.broadcastProcessed(
                localBroadcastNostrEventRequest.broadcastNostrEventRequest,
                "failed"
            )
        } finally {
            withContext(NonCancellable) {
                registeredLinkPreviewJob?.let { job ->
                    nostrRepository.unregisterLinkPreviewPublish(
                        localBroadcastNostrEventRequest.broadcastNostrEventRequest.nostrEventId,
                        job,
                    )
                }
                registeredDeliveryReceiptJob?.let { job ->
                    nostrRepository.unregisterDeliveryReceiptPublish(
                        localBroadcastNostrEventRequest.broadcastNostrEventRequest.nostrEventId,
                        job,
                    )
                }
                afterBroadcastWorkerExitForTest?.invoke(localBroadcastNostrEventRequest.broadcastNostrEventRequest.id)
            }
        }
    }

    /**
     * Retries transient `failed` broadcasts within the same session whenever their target relay
     * reconnects or after an exponential backoff while the relay is connected. Never touches
     * `processing` (in-flight) or terminal `rejected` rows.
     */
    private suspend fun retryFailedBroadcasts(): Unit = coroutineScope {
        launch {
            var previousConnected = emptyMap<String, Boolean>()
            relaysSocketManager.userRelayPoolStatus.collect { statusByUrl ->
                val currentNormalized = buildMap<String, Boolean> {
                    statusByUrl.forEach { (url, connected) ->
                        val key = normalizedRelayComparisonKey(url)
                        put(key, (this[key] == true) || connected)
                    }
                }
                val newlyConnected = currentNormalized.entries
                    .filter { (relayKey, isConnected) ->
                        isConnected && previousConnected[relayKey] != true
                    }
                    .mapTo(HashSet()) { it.key }
                previousConnected = currentNormalized

                if (newlyConnected.isNotEmpty()) {
                    sweepFailedBroadcasts(reconnectedRelays = newlyConnected)
                }
            }
        }

        launch {
            while (currentCoroutineContext().isActive) {
                delay(FAILED_BROADCAST_RETRY_SWEEP_INTERVAL)
                sweepFailedBroadcasts(reconnectedRelays = emptySet())
            }
        }
    }

    internal suspend fun sweepFailedBroadcastsForTest(reconnectedRelays: Set<String> = emptySet()) =
        sweepFailedBroadcasts(reconnectedRelays)

    private suspend fun sweepFailedBroadcasts(reconnectedRelays: Set<String>) {
        guardPump("failed broadcast retry sweep") {
            val connectedRelays = relaysSocketManager.userRelayPoolStatus.value
                .filterValues { it }
                .keys
            if (connectedRelays.isEmpty() && reconnectedRelays.isEmpty()) return

            failedBroadcastRetryMutex.withLock {
                val now = Clock.System.now()
                val failed = nostrRepository.getFailedBroadcastNostrEventRequests()
                val inFlightIds = nostrRepository.getInFlightBroadcastNostrEventRequestIds()
                val idsToRequeue = failedBroadcastRetryTracker.selectIdsToRequeue(
                    failedRequests = failed,
                    connectedRelays = connectedRelays,
                    reconnectedRelays = reconnectedRelays,
                    now = now,
                    inFlightRequestIds = inFlightIds,
                )
                if (idsToRequeue.isNotEmpty()) {
                    // Run DB requeue and in-memory retry accounting together under NonCancellable
                    // so cancellation right after DB commit cannot skip attempt accounting.
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        val requeuedIds = nostrRepository.requeueFailedBroadcastNostrEventRequestsReturningIds(idsToRequeue)
                        if (requeuedIds.isNotEmpty()) {
                            failedBroadcastRetryTracker.recordRequeued(requeuedIds, now)
                        }
                    }
                }
            }
        }
    }
}