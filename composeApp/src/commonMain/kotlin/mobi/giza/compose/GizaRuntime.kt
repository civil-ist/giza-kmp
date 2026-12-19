package mobi.giza.compose

import com.vitorpamplona.marmot.client.MarmotManager
import mobi.giza.compose.managers.DeviceGroupMarmotPublisher
import mobi.giza.compose.managers.DeviceGroupStores
import mobi.giza.compose.managers.DisappearingMessageSweeper
import mobi.giza.compose.managers.MarmotEngine
import mobi.giza.compose.managers.ProtocolRetention
import co.touchlab.kermit.Logger
import fr.acinq.phoenix.PhoenixGlobal
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import mobi.giza.compose.bunker.GroupBunkerManager
import mobi.giza.compose.identity.DefaultIdentity
import mobi.giza.compose.identity.remote.RemoteSignerPool
import mobi.giza.compose.hermes.HermesEndpointStore
import mobi.giza.compose.hermes.HermesProvisioningClient
import mobi.giza.compose.managers.BackgroundSyncPass
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import mobi.giza.compose.notifications.NotificationDispatcher
import mobi.giza.compose.notifications.NotificationResources
import mobi.giza.compose.notifications.PlatformNotifier
import mobi.giza.compose.notifications.VisibleConversation
import mobi.giza.compose.notifications.platformNotifier
import mobi.giza.compose.database.repository.DatabaseChatRepository
import mobi.giza.compose.database.repository.DatabaseConfederationRepository
import mobi.giza.compose.database.repository.DatabaseDkgRepository
import mobi.giza.compose.database.repository.DatabaseFrostSigningRepository
import mobi.giza.compose.database.repository.DatabaseGroupInboxRepository
import mobi.giza.compose.database.repository.DatabaseMarmotRepository
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import mobi.giza.compose.database.repository.DatabaseSearchRepository
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.managers.AuxDatabaseManager
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.ui.view.model.NotaryViewModel
import mobi.giza.compose.ui.view.model.SynchronizationViewModel

/**
 * Everything the app runs on that is not a screen: the database, the repositories over it, the
 * relay pool and the engines that sync and send. One per process.
 *
 * It used to be built in `remember { }` blocks inside `GizaNavHost`, which meant nothing could run
 * without a UI -- a background job had no database or relay pool to use unless it built a second
 * one, and a second one is two Room instances on `aux.db` that cannot see each other's writes, two
 * sockets per relay, and two writers ratcheting one room's MLS state. It also meant an Android
 * activity recreated over a living process built fresh repositories beside the view models that
 * held on to the old ones. See docs/notifications-and-background-sync.md, D4.
 *
 * Created by whatever owns the process: `GizaApplication` on Android, `MainViewController` on iOS,
 * `main()` on desktop once the passphrase is in. Everything else asks [current] or [getOrCreate].
 *
 * The two engines are still `ViewModel`s by name. Neither ever used `viewModelScope` -- both run on
 * the [ioScope] they are given -- so constructing them here rather than through a `ViewModelStore`
 * changes nothing about how they run, only that there is one of each.
 */
class GizaRuntime(
    val gizaGlobal: GizaGlobal,
    val phoenixGlobal: PhoenixGlobal,
) {
    private val logger = Logger.withTag(TAG)

    val ioScope: CoroutineScope = CoroutineScope(
        Dispatchers.IO + SupervisorJob() + CoroutineExceptionHandler { _, throwable ->
            logger.e("Caught exception: ${throwable.message}", throwable)
        }
    )

    /**
     * The identity the app is running as. Written by `SovereignWalletViewModel`, read by every
     * repository and engine below. Owned here rather than by that view model so that the engines,
     * which live as long as the process, are not left holding a flow an old activity owned.
     */
    val activeIdentity: MutableStateFlow<Identity?> = MutableStateFlow(null)

    /** Session-scoped internal opt-ins; no Devices UI or default enablement. */
    @OptIn(ExperimentalAtomicApi::class)
    private val deviceGroupOptIns = AtomicReference<Set<String>>(emptySet())

    @OptIn(ExperimentalAtomicApi::class)
    fun isDeviceGroupOptedIn(publicKey: String): Boolean = publicKey in deviceGroupOptIns.load()

    @OptIn(ExperimentalAtomicApi::class)
    fun setDeviceGroupOptIn(publicKey: String, enabled: Boolean) {
        while (true) {
            val current = deviceGroupOptIns.load()
            val updated = if (enabled) current + publicKey else current - publicKey
            if (deviceGroupOptIns.compareAndSet(current, updated)) break
        }
        transitionActiveIdentity(activeIdentity.value)
    }

    /** Retire the previous owner-scoped engine before publishing a new active identity. */
    @OptIn(ExperimentalAtomicApi::class)
    fun transitionActiveIdentity(identity: Identity?) {
        val optedIn = deviceGroupOptIns.load()
        val owner = identity?.nostrPublicKey?.takeIf {
            ExperimentalFeatures.deviceGroups && it in optedIn && identity.signer != null
        }
        auxDatabaseManager.auxDatabase.prepareMarmotEngineForIdentity(
            deviceGroupOwner = owner,
            identityToken = identity.takeIf { owner != null },
            factory = if (owner == null) null else ({ database ->
                var isEngineActive: () -> Boolean = { true }
                val stores = DeviceGroupStores(database, owner) { isEngineActive() }
                val signer = checkNotNull(identity?.signer)
                check(signer.pubKey == owner) { "Device-group signer and profile owner differ" }
                val engineScope = CoroutineScope(ioScope.coroutineContext + SupervisorJob(ioScope.coroutineContext[Job]))
                MarmotEngine(
                    database = database,
                    scope = engineScope,
                    deviceStores = stores,
                    managerFactory = { store, obligations ->
                        MarmotManager(
                            signer = signer,
                            store = store,
                            messageStore = null,
                            keyPackageStore = stores.keyPackageRotation,
                            publisher = DeviceGroupMarmotPublisher(synchronization.relaysSocketManager),
                            publishObligationStore = obligations,
                            scope = engineScope,
                            deviceGroupConfig = stores.config(emptyList()) {
                                chatRepository.getDmRelaysForPublicKey(owner).map { it.url }
                                    .ifEmpty { Relays.DefaultDMRelayList.map { relay -> relay.url } }
                            },
                        )
                    },
                ).also { created -> isEngineActive = { created.isActive } }
            }),
        )
        activeIdentity.value = identity
    }

    /** Dedicated NIP-46 bunker client & signer factory, isolated from Giza's DM/outbox relay pool. */
    val remoteSignerPool: RemoteSignerPool by lazy {
        RemoteSignerPool(scope = ioScope)
    }

    /** Non-secret endpoint configuration for the Hermes provisioning server (`agents.civil.ist`). */
    val hermesEndpointStore: HermesEndpointStore by lazy {
        HermesEndpointStore(phoenixGlobal)
    }

    /** Dedicated Ktor + NIP-98 client for Hermes profile provisioning, isolated from Giza's relay pool. */
    val hermesClient: HermesProvisioningClient by lazy {
        HermesProvisioningClient(endpointUrlProvider = { hermesEndpointStore.loadEndpointUrl() })
    }

    /** NIP-46 bunker server hosting keyed groups as org remote signers for external Nostr apps. */
    val groupBunkerManager: GroupBunkerManager by lazy {
        val manager = GroupBunkerManager(
            chatRepository = chatRepository,
            frostSigningRepository = frostSigningRepository,
            activeUserPublicKeyProvider = { activeIdentity.value?.nostrPublicKey },
            scope = ioScope,
        )
        // Stop any active group bunkers when the active signing identity switches or signs out
        // so a previous identity's listeners can never remain active under a different account.
        ioScope.launch {
            var lastPubKey = activeIdentity.value?.nostrPublicKey
            activeIdentity.collect { identity ->
                val currentPubKey = identity?.nostrPublicKey
                if (lastPubKey != null && currentPubKey != lastPubKey) {
                    manager.stopAll()
                }
                lastPubKey = currentPubKey
            }
        }
        manager
    }

    val auxDatabaseManager: AuxDatabaseManager = AuxDatabaseManager(gizaGlobal)

    val nostrRepository: DatabaseNostrRepository by lazy {
        DatabaseNostrRepository(database = auxDatabaseManager.auxDatabase, ioScope, activeIdentity = activeIdentity)
    }

    val chatRepository: DatabaseChatRepository by lazy {
        DatabaseChatRepository(database = auxDatabaseManager.auxDatabase, ioScope, activeIdentity = activeIdentity)
    }

    val dkgRepository: DatabaseDkgRepository by lazy {
        DatabaseDkgRepository(database = auxDatabaseManager.auxDatabase, ioScope)
    }

    val frostSigningRepository: DatabaseFrostSigningRepository by lazy {
        DatabaseFrostSigningRepository(database = auxDatabaseManager.auxDatabase, ioScope)
    }

    val confederationRepository: DatabaseConfederationRepository by lazy {
        DatabaseConfederationRepository(database = auxDatabaseManager.auxDatabase, ioScope, activeIdentity = activeIdentity)
    }

    val groupDmRepository: mobi.giza.compose.database.repository.DatabaseGroupDmRepository by lazy {
        mobi.giza.compose.database.repository.DatabaseGroupDmRepository(
            database = auxDatabaseManager.auxDatabase,
            activeIdentity = activeIdentity,
        )
    }

    val storedSecretRepository: mobi.giza.compose.database.repository.DatabaseStoredSecretRepository by lazy {
        mobi.giza.compose.database.repository.DatabaseStoredSecretRepository(
            database = auxDatabaseManager.auxDatabase,
            activeIdentity = activeIdentity,
        )
    }

    val groupInboxRepository: DatabaseGroupInboxRepository by lazy {
        DatabaseGroupInboxRepository(database = auxDatabaseManager.auxDatabase, ioScope, activeIdentity = activeIdentity)
    }

    val marmotRepository: DatabaseMarmotRepository by lazy {
        DatabaseMarmotRepository(database = auxDatabaseManager.auxDatabase, ioScope)
    }

    val searchRepository: DatabaseSearchRepository by lazy {
        DatabaseSearchRepository(database = auxDatabaseManager.auxDatabase)
    }

    /** Sends what this device has queued: seals gift wraps, encrypts Marmot events, signs. */
    val notary: NotaryViewModel by lazy {
        NotaryViewModel(
            activeIdentityStateFlow = activeIdentity,
            nostrRepository = nostrRepository,
            chatRepository = chatRepository,
            marmotRepository = marmotRepository,
            scope = ioScope,
        )
    }

    /** The relay pool, the request pumps and the live subscriptions. */
    val synchronization: SynchronizationViewModel by lazy {
        SynchronizationViewModel(
            activeIdentityStateFlow = activeIdentity,
            nostrRepository = nostrRepository,
            chatRepository = chatRepository,
            relayRepository = nostrRepository,
            scope = ioScope,
            confederationRepository = confederationRepository,
            groupDmRepository = groupDmRepository,
            groupInboxRepository = groupInboxRepository,
            database = auxDatabaseManager.auxDatabase,
        )
    }

    /** Where notifications are shown, on this platform. */
    val notifier: PlatformNotifier by lazy { platformNotifier(gizaGlobal.platformContext) }

    /** New lines into notifications, for the identity running. docs/notifications-and-background-sync.md. */
    val notificationDispatcher: NotificationDispatcher by lazy {
        NotificationDispatcher(
            database = auxDatabaseManager.auxDatabase,
            notifier = notifier,
            strings = { NotificationResources.strings() },
            appVisible = AppLifecycle.isVisible,
            visibleChatRoomId = VisibleConversation.chatRoomId,
            syncPending = { publicKey ->
                nostrRepository.observePendingNegentropySynchronizeRequests(publicKey).map { it != null }
            },
        )
    }

    /**
     * The dispatcher, running for whichever identity is active and holds a key -- a public-key
     * identity can open nothing, so has nothing to be told about (D6). Started on first read.
     */
    val notifications: Job by lazy {
        ioScope.launch {
            runCatching { notifier.prepare(NotificationResources.channelNames()) }
                .onFailure { logger.e("Could not prepare notification channels", it) }
            activeIdentity.collectLatest { identity ->
                if (identity == null || !identity.canSign) return@collectLatest
                notificationDispatcher.run(identity.nostrPublicKey)
            }
        }
    }

    /**
     * Deletes what has disappeared, whenever something falls due, for as long as the process
     * lives, and takes down any notification still showing it. docs/disappearing-messages.md,
     * Phase 4. Started on first read, beside [notifications].
     */
    val disappearing: Job by lazy {
        ioScope.launch {
            DisappearingMessageSweeper.run(auxDatabaseManager.auxDatabase, ProtocolRetention) { swept ->
                notificationDispatcher.withdraw(swept.messageIds)
            }
        }
    }

    /**
     * One bounded sync while off screen, run by the platform's scheduler: WorkManager, a
     * BGTaskScheduler task. docs/notifications-and-background-sync.md, Phase 9.
     */
    val backgroundSync: BackgroundSyncPass by lazy {
        BackgroundSyncPass(
            activeIdentity = activeIdentity,
            transitionIdentity = ::transitionActiveIdentity,
            loadDefaultIdentity = { DefaultIdentity.load(phoenixGlobal) },
            startEngines = {
                synchronization
                notary
                notifications
                disappearing
            },
            syncPending = { publicKey ->
                nostrRepository.observePendingNegentropySynchronizeRequests(publicKey).map { it != null }
            },
            outboundQueued = { publicKey ->
                combine(
                    chatRepository.observeUnsealedGiftWrapPayloads(publicKey).map { it.size },
                    marmotRepository.observeUnprocessedMarmotInnerEvents(publicKey).map { it.size },
                    nostrRepository.observeUnsignedNostrEvents(publicKey).map { it.size },
                    nostrRepository.observePendingBroadcastNostrEventRequests().map { if (it != null) 1 else 0 },
                ) { seals, inner, unsigned, broadcast -> seals + inner + unsigned + broadcast }
            },
            dispatcher = notificationDispatcher,
            ledger = auxDatabaseManager.auxDatabase.notificationDao(),
        )
    }

    private val backgroundGrace = BackgroundGraceCoordinator(scope = ioScope)

    /**
     * The app left the screen. Where the platform grants a moment (iOS), the connections are held
     * for it, inside a background task, so what was queued can still be sent. Phase 8.
     */
    fun enteredBackground() {
        backgroundGrace.enteredBackground()
    }

    fun enteredForeground() {
        backgroundGrace.enteredForeground()
    }

    companion object {
        private const val TAG = "GizaRuntime"

        @OptIn(ExperimentalAtomicApi::class)
        private val instance = ProcessSingleton<GizaRuntime>()

        /** The runtime, if whatever owns the process has made it. */
        fun current(): GizaRuntime? = instance.current()

        /** The runtime, made by [create] if nothing has made it yet. [create] runs at most once. */
        fun getOrCreate(create: () -> GizaRuntime): GizaRuntime = instance.getOrCreate(create)
    }
}

/**
 * Coordinates [AppLifecycle.KEEP_GRACE] across background/foreground transitions without flaking
 * [AppLifecycle.holdConnections] to `false` between visibility changes and grace acquisition, and
 * without allowing an older cancelled grace job to release a newer grace hold.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class BackgroundGraceCoordinator(
    private val scope: CoroutineScope,
    private val graceDuration: () -> Duration = { platformBackgroundGrace },
    private val runInBackgroundTask: suspend (String, suspend () -> Unit) -> Unit = { name, block ->
        inPlatformBackgroundTask(name, block)
    },
    private val keepConnected: (String) -> Unit = AppLifecycle::keepConnected,
    private val releaseConnected: (String) -> Unit = AppLifecycle::release,
    private val markBackground: () -> Unit = AppLifecycle::enteredBackground,
    private val markForeground: () -> Unit = AppLifecycle::enteredForeground,
) {
    private val generation = AtomicLong(0L)
    private var graceJob: Job? = null

    fun enteredBackground() {
        val grace = graceDuration()
        if (grace <= Duration.ZERO) {
            markBackground()
            return
        }

        val myGeneration = generation.incrementAndFetch()
        // Acquire KEEP_GRACE BEFORE dropping visibility so holdConnections stays continuously
        // true rather than flapping true -> false -> true and cancelling/reopening live subs.
        keepConnected(AppLifecycle.KEEP_GRACE)
        markBackground()
        graceJob?.cancel()
        graceJob = scope.launch {
            try {
                runInBackgroundTask("giza-grace") {
                    delay(grace)
                }
            } finally {
                withContext(NonCancellable) {
                    if (generation.load() == myGeneration) {
                        releaseConnected(AppLifecycle.KEEP_GRACE)
                    }
                }
            }
        }
    }

    fun enteredForeground() {
        generation.incrementAndFetch()
        // Mark visible BEFORE cancelling graceJob or releasing KEEP_GRACE so returning during
        // the grace window keeps holdConnections continuously true.
        markForeground()
        graceJob?.cancel()
        graceJob = null
        releaseConnected(AppLifecycle.KEEP_GRACE)
    }
}

/**
 * One value per process, made on first ask. A race between two first asks builds two and keeps
 * whichever was published first; the loser is dropped before anything has been started on it, which
 * is only true because [GizaRuntime] starts nothing in its constructor -- every engine is lazy.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class ProcessSingleton<T : Any> {
    private val reference = AtomicReference<T?>(null)

    fun current(): T? = reference.load()

    fun getOrCreate(create: () -> T): T {
        reference.load()?.let { return it }
        val made = create()
        return if (reference.compareAndSet(null, made)) made else reference.load()!!
    }
}
