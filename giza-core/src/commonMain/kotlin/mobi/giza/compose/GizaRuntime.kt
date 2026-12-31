package mobi.giza.compose

import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.take
import com.vitorpamplona.marmot.client.MarmotManager
import com.vitorpamplona.marmot.features.deviceGroup.MarmotDeviceGroupConfig
import mobi.giza.compose.managers.DeviceGroupMarmotPublisher
import mobi.giza.compose.managers.DeviceGroupOptInStore
import mobi.giza.compose.managers.DeviceGroupRouter
import mobi.giza.compose.managers.DeviceGroupStores
import mobi.giza.compose.managers.GizaHistoryMessageStore
import mobi.giza.compose.managers.DisappearingMessageSweeper
import mobi.giza.compose.managers.MarmotEngine
import mobi.giza.compose.managers.ProtocolRetention
import co.touchlab.kermit.Logger
import fr.acinq.phoenix.PhoenixGlobal
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import mobi.giza.compose.bunker.GroupBunkerManager
import mobi.giza.compose.identity.DefaultIdentity
import mobi.giza.compose.identity.remote.RemoteSignerPool
import mobi.giza.compose.hermes.HermesEndpointStore
import mobi.giza.compose.hermes.HermesProvisioningClient
import mobi.giza.compose.managers.BackgroundSyncPass
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import mobi.giza.compose.notifications.NotificationDispatcher
import mobi.giza.compose.notifications.PlatformNotifier
import mobi.giza.compose.notifications.VisibleConversation
import mobi.giza.compose.notifications.platformNotifier
import mobi.giza.compose.notifications.HostReminderSync
import mobi.giza.compose.notifications.ReminderScheduler
import mobi.giza.compose.notifications.platformReminderScheduler
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.title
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
import mobi.giza.compose.managers.NotaryEngine
import mobi.giza.compose.managers.SynchronizationEngine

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
    /** Who the app is: its name, its `client` tag, its desktop directory (docs/giza-library.md, D3). */
    val host: GizaHost,
    /** Words and a picture decoder, from whatever draws the app (docs/giza-library.md, Phase 2). */
    val presentation: PresentationServices,
    /** The kinds the host owns, and what the engine does with them (docs/giza-library.md, Phase 5). */
    val extensions: mobi.giza.compose.extension.GizaExtensions = mobi.giza.compose.extension.GizaExtensions.NONE,
) {
    init {
        // The signing and expiry rules are static and read the process's extensions; install them
        // before anything this runtime starts can ask.
        mobi.giza.compose.extension.HostExtensions.install(extensions)
        Relays.installHostDmRelayOverrides(host.dmRelayOverrides, host.dmRelayEnvVar)
    }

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

    /** Persistent per-profile explicit dogfooding opt-ins for device groups (off by default). */
    val deviceGroupOptInStore: DeviceGroupOptInStore by lazy {
        DeviceGroupOptInStore(phoenixGlobal)
    }

    /** Serializes profile opt-in toggles and identity/engine transitions so activeIdentity and the active MarmotEngine slot never skew. */
    private val identityTransitions = IdentityTransitionCoordinator(
        activeIdentity = activeIdentity,
        databaseProvider = { auxDatabaseManager.auxDatabase },
        loadInitialOptIns = { deviceGroupOptInStore.loadOptedInPublicKeys() },
        persistOptIn = { publicKey, enabled -> deviceGroupOptInStore.setOptedIn(publicKey, enabled) },
        engineFactory = { owner, identity, database ->
            var isEngineActive: () -> Boolean = { true }
            val stores = DeviceGroupStores(database, owner) { isEngineActive() }
            val signer = checkNotNull(identity.signer)
            check(identity.supportsDeviceGroups) { "Device groups require a signing identity" }
            check(signer.pubKey == owner) { "Device-group signer and profile owner differ" }
            val platform = getPlatform()
            val engineScope = CoroutineScope(ioScope.coroutineContext + SupervisorJob(ioScope.coroutineContext[Job]))
            MarmotEngine(
                database = database,
                scope = engineScope,
                deviceStores = stores,
                managerFactory = { store, obligations ->
                    MarmotManager(
                        signer = signer,
                        store = store,
                        messageStore = GizaHistoryMessageStore(
                            database = database,
                            ownerPublicKey = owner,
                            stores = stores,
                        ),
                        keyPackageStore = stores.keyPackageRotation,
                        publisher = DeviceGroupMarmotPublisher(synchronization.relaysSocketManager),
                        publishObligationStore = obligations,
                        // MarmotEngine owns the single convergence settler on engineScope under
                        // stateTransitionMutex so background settlement never bypasses the unified
                        // lock order (DeviceGroupRouter.mutex -> stateTransitionMutex -> Room writer).
                        scope = null,
                        deviceGroupConfig = MarmotDeviceGroupConfig(
                            trustStore = stores.trust,
                            privateKeyPackageStore = stores.privateKeyPackages,
                            relays = emptyList(),
                            relayProvider = {
                                chatRepository.getDmRelaysForPublicKey(owner).map { it.url }
                                    .ifEmpty { Relays.DefaultDMRelayList.map { relay -> relay.url } }
                            },
                            workStore = stores.marmotWork,
                            outboxStore = stores.outbox,
                            client = host.clientTag,
                            platform = platform.devicePlatformLabel,
                        ),
                    )
                },
            ).also { created -> isEngineActive = { created.isActive } }
        },
    )

    val deviceGroupOptIns: StateFlow<Set<String>> get() = identityTransitions.optInPublicKeys
    val activeDeviceGroupRouter: StateFlow<DeviceGroupRouter?> get() = identityTransitions.activeDeviceGroupRouter

    fun isDeviceGroupOptedIn(publicKey: String): Boolean = identityTransitions.isDeviceGroupOptedIn(publicKey)

    fun setDeviceGroupOptIn(publicKey: String, enabled: Boolean) =
        identityTransitions.setDeviceGroupOptIn(publicKey, enabled)

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observePendingDeviceLinkCount(publicKey: String): Flow<Int> {
        val normalized = publicKey.lowercase()
        return combine(
            activeIdentity,
            deviceGroupOptIns,
            activeDeviceGroupRouter.flatMapLatest { router -> router?.state ?: flowOf(null) },
        ) { identity, optedIn, snapshot ->
            if (
                identity == null ||
                !identity.supportsDeviceGroups ||
                !identity.nostrPublicKey.equals(normalized, ignoreCase = true) ||
                normalized !in optedIn ||
                snapshot == null ||
                !snapshot.ownerPublicKey.equals(normalized, ignoreCase = true)
            ) {
                0
            } else {
                snapshot.pendingIncomingRequestCount
            }
        }.distinctUntilChanged()
    }

    /** Retire the previous owner-scoped engine before publishing a new active identity. */
    fun transitionActiveIdentity(identity: Identity?) = identityTransitions.transitionActiveIdentity(identity)

    /** Atomically verifies [expected] under the identity transition lock before retiring and switching to [next]. */
    fun compareAndTransitionActiveIdentity(expected: Identity?, next: Identity?): Boolean =
        identityTransitions.compareAndTransitionActiveIdentity(expected, next)

    /** Dedicated NIP-46 bunker client & signer factory, isolated from Giza's DM/outbox relay pool. */
    val remoteSignerPool: RemoteSignerPool by lazy {
        RemoteSignerPool(clientMetadata = RemoteSignerPool.clientMetadataOf(host), scope = ioScope)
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

    /** Profiles' recovery phrases, read only, for a host's own wallet (docs/giza-library.md, D9). */
    val seedAccess: mobi.giza.compose.identity.SeedAccess by lazy { mobi.giza.compose.identity.SeedAccess(phoenixGlobal) }

    val auxDatabaseManager: AuxDatabaseManager = AuxDatabaseManager(gizaGlobal, host.legacyNames)

    val nostrRepository: DatabaseNostrRepository by lazy {
        DatabaseNostrRepository(
            database = auxDatabaseManager.auxDatabase,
            scope = ioScope,
            activeIdentity = activeIdentity,
            lifecycleHooks = extensions.lifecycle,
        )
    }

    val chatRepository: DatabaseChatRepository by lazy {
        DatabaseChatRepository(
            database = auxDatabaseManager.auxDatabase,
            ioScope,
            activeIdentity = activeIdentity,
            // A room deleted by hand takes its files with it (docs/p2p-media-webtorrent.md, D9), in
            // the process's scope: the screen that asked is already leaving.
            onAttachmentsDeleted = { gone -> attachmentSweeper.remove(gone).kept },
        )
    }

    val dkgRepository: DatabaseDkgRepository by lazy {
        DatabaseDkgRepository(database = auxDatabaseManager.auxDatabase, ioScope, activeIdentity = activeIdentity)
    }

    val frostSigningRepository: DatabaseFrostSigningRepository by lazy {
        DatabaseFrostSigningRepository(database = auxDatabaseManager.auxDatabase, ioScope, activeIdentity = activeIdentity)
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
        DatabaseMarmotRepository(
            database = auxDatabaseManager.auxDatabase,
            scope = ioScope,
            keyPackageClientName = host.keyPackageClientName,
        )
    }

    val searchRepository: DatabaseSearchRepository by lazy {
        DatabaseSearchRepository(database = auxDatabaseManager.auxDatabase)
    }

    /** Sends what this device has queued: seals gift wraps, encrypts Marmot events, signs. */
    val notary: NotaryEngine by lazy {
        NotaryEngine(
            activeIdentityStateFlow = activeIdentity,
            nostrRepository = nostrRepository,
            chatRepository = chatRepository,
            marmotRepository = marmotRepository,
            scope = ioScope,
        )
    }

    /** The relay pool, the request pumps and the live subscriptions. */
    val synchronization: SynchronizationEngine by lazy {
        SynchronizationEngine(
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
            strings = { presentation.notificationStrings() },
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
            runCatching { notifier.prepare(presentation.notificationChannelNames()) }
                .onFailure { logger.e("Could not prepare notification channels", it) }
            activeIdentity.collectLatest { identity ->
                if (identity == null || !identity.canSign) return@collectLatest
                notificationDispatcher.run(identity.nostrPublicKey)
            }
        }
    }

    /** Where the host's reminders are scheduled, on this platform. */
    val reminderScheduler: ReminderScheduler by lazy { platformReminderScheduler(gizaGlobal.platformContext) }

    /**
     * The host's daily reminders ([mobi.giza.compose.extension.GizaExtensions.reminders]), kept scheduled as the host declares
     * them, for as long as the process lives. Nothing for a host with none. Started on first read,
     * beside [notifications].
     */
    val reminders: Job by lazy {
        ioScope.launch {
            val declared = extensions.reminders ?: return@launch
            // Retries its own failures, so it ends only with the process.
            HostReminderSync(declared, reminderScheduler).run()
        }
    }

    /**
     * Deletes what has disappeared, whenever something falls due, for as long as the process
     * lives, and takes down any notification still showing it. docs/disappearing-messages.md,
     * Phase 4. Started on first read, beside [notifications].
     */
    val disappearing: Job by lazy {
        ioScope.launch {
            DisappearingMessageSweeper.run(
                database = auxDatabaseManager.auxDatabase,
                retention = ProtocolRetention,
                onSwept = { swept -> notificationDispatcher.withdraw(swept.messageIds) },
                alongside = { now -> attachmentSweeper.sweep(now) },
            )
        }
    }

    /**
     * Files in chat, for the identity running (docs/p2p-media-webtorrent.md, Phase 8): the
     * transfer engine, sending, and fetching what arrives. Kept beside the database, in the app's
     * own storage.
     */
    val media: mobi.giza.compose.nostr.media.MediaRuntime by lazy {
        val root = mobi.giza.compose.database.builder.PlatformDatabaseBuilder.getDatabaseKeyDirectory(gizaGlobal.platformContext)
        mobi.giza.compose.nostr.media.MediaRuntime(
            database = auxDatabaseManager.auxDatabase,
            chatRepository = chatRepository,
            publishTransport = { synchronization.relaysSocketManager },
            directory = root.resolve(MEDIA_DIRECTORY).toString(),
            scope = ioScope,
            // Every Blossom fetch, upload and delete goes through the client remote media does:
            // `https` to public hosts, DNS pinned, redirects checked, a byte ceiling, timeouts.
            http = blossomHttp,
            describeImage = presentation::describeImage,
        )
    }

    /** The hardened client a file's Blossom copy goes through (docs/p2p-media-webtorrent.md, D5). */
    private val blossomHttp: io.ktor.client.HttpClient by lazy {
        mobi.giza.compose.network.SafeRemoteMediaHttpClient.createBlossomClient()
    }

    /** [media], running for whichever identity is active. Started on first read, beside [disappearing]. */
    val files: Job by lazy {
        ioScope.launch { media.run(activeIdentity) }
    }

    /**
     * Voice calls, for the identity running (docs/p2p-voice-calls.md, Phase 4): NIP-AC signalling
     * over each peer's DM relays, this platform's libwebrtc, and rings only in a conversation the
     * user has with the caller -- one to one, or a group (D1; docs/p2p-group-calls.md, G4-G6).
     */
    val calls: mobi.giza.compose.calls.CallRuntime by lazy {
        mobi.giza.compose.calls.CallRuntime(
            engineFactory = { mobi.giza.compose.calls.platformCallMediaEngine(gizaGlobal.platformContext) },
            publisher = {
                mobi.giza.compose.nostr.media.DmRelayWrapPublisher(
                    synchronization.relaysSocketManager,
                    relaysFor = { mobi.giza.compose.nostr.media.DmRelayWrapPublisher.dmRelaysOf(auxDatabaseManager.auxDatabase, it) },
                )
            },
            scope = ioScope,
            // The conversation an offer rings in -- the one-to-one room with the caller, or a group
            // whose people it names -- unless this identity's settings say nobody (D1; G4-G6).
            roomOf = { me, offer ->
                mobi.giza.compose.calls.CallSettings.ringing(
                    callSettings.get(me),
                    mobi.giza.compose.calls.CallTargets.roomFor(auxDatabaseManager.auxDatabase, me, offer),
                )
            },
            // STUN, the default unless set, and TURN if the person set one (D4).
            iceServers = { me -> mobi.giza.compose.calls.CallSettings.iceServersOf(callSettings.get(me)) },
            // The call's line in its conversation, stored on this device only (D7).
            onFinished = { me, record ->
                mobi.giza.compose.calls.CallLines.write(
                    database = auxDatabaseManager.auxDatabase,
                    me = me,
                    room = record.roomId ?: mobi.giza.compose.calls.CallLines.roomOf(auxDatabaseManager.auxDatabase, me, record.peer),
                    record = record,
                )
            },
            history = {
                auxDatabaseManager.auxDatabase.chatMessageDao()
                    .hasAnyOfType(mobi.giza.compose.database.model.ChatMessage.TYPE_VOICE_CALL)
            },
            // Everyone in a group call sees the address, once per identity (docs/p2p-group-calls.md, G9).
            groupNoticeSeen = { me -> callSettings.get(me).groupNoticeSeen },
            markGroupNoticeSeen = { me -> callSettings.setGroupNoticeSeen(me) },
            // Who is in a Marmot group's call, said to the group (docs/p2p-group-calls.md, Phase 7).
            announce = { me, roomId, notice -> announceCallPresence(me, roomId, notice) },
        )
    }

    /** Each identity's call settings (docs/p2p-voice-calls.md, D1 and D4). */
    val callSettings: mobi.giza.compose.calls.CallSettingsStore by lazy {
        mobi.giza.compose.calls.CallSettingsStore(auxDatabaseManager.auxDatabase)
    }

    /** A caller's name as the user knows them, for a call's notifications; a short key when unknown. */
    suspend fun callerName(publicKey: String): String =
        auxDatabaseManager.auxDatabase.profileDao().getProfileByPublicKeys(listOf(publicKey))
            .firstOrNull()?.humanReadableNameOrPubkey()
            ?: publicKey.take(8)

    /**
     * How a call is named where it rings and runs: the person, or a group's name -- drawn as the
     * room draws it -- with who is calling (docs/p2p-group-calls.md, Phase 4).
     */
    suspend fun callTitle(call: mobi.giza.compose.calls.CallState.Active): mobi.giza.compose.calls.CallTitle =
        mobi.giza.compose.calls.CallTitles.of(call, roomTitle = ::roomTitle, nameOf = ::callerName)

    /**
     * Queues [notice] into [roomId] as an application message, for the notary to send, when the
     * room is a Marmot group this identity is still in; anywhere else it goes nowhere, since in a
     * NIP-17 room it would be a written message to everyone (docs/p2p-group-calls.md, Phase 7).
     */
    private suspend fun announceCallPresence(me: String, roomId: String, notice: mobi.giza.compose.nostr.call.CallPresence.Notice) {
        val database = auxDatabaseManager.auxDatabase
        val room = database.chatRoomDao().findChatRoomById(roomId) ?: return
        if (room.chatRoom.mlsGroupState == null || room.chatRoom.leftGroupAt != null) return
        if (!room.chatRoom.userPublicKey.equals(me, ignoreCase = true)) return
        val tags = mobi.giza.compose.nostr.call.CallPresence.tagsFor(notice)
        val kind = mobi.giza.compose.nostr.call.CallPresence.KIND
        var createdAt = kotlin.time.Clock.System.now().epochSeconds
        repeat(4) {
            val id = com.vitorpamplona.quartz.nip01Core.crypto.EventHasher.hashId(me, createdAt, kind, tags, "")
            if (database.marmotInnerEventDao().getById(id) == null) {
                database.marmotInnerEventDao().upsert(
                    mobi.giza.compose.database.model.MarmotInnerEvent(
                        id = id,
                        publicKey = me,
                        marmotGroupEventId = null,
                        tags = tags,
                        content = "",
                        chatRoomId = roomId,
                        kind = kind,
                        createdAt = kotlin.time.Instant.fromEpochSeconds(createdAt),
                    ),
                )
                return
            }
            createdAt += 1
        }
    }

    /**
     * Who of [roomId] may be rung into its group call, with their names: its members but the
     * active identity (docs/p2p-group-calls.md, G1, inviting).
     */
    suspend fun callInvitees(roomId: String): List<Pair<String, String>> {
        val room = auxDatabaseManager.auxDatabase.chatRoomDao().findChatRoomById(roomId) ?: return emptyList()
        val members = mobi.giza.compose.calls.CallTargets.membersOf(room) ?: return emptyList()
        return room.accountParticipants
            .map { it.participant.participantPublicKey.lowercase() to it }
            .filter { (key, _) -> key in members }
            .map { (key, participant) -> key to (participant.profile?.humanReadableNameOrPubkey() ?: key.take(8)) }
    }

    /** A conversation's name as the chat list draws it, or null for one with none. */
    suspend fun roomTitle(roomId: String): String? =
        auxDatabaseManager.auxDatabase.chatRoomDao().findChatRoomById(roomId)?.chatRoom?.title

    /** [calls], running for whichever identity is active, and this platform ringing for them. Beside [files]. */
    /**
     * Nearby messaging over the Bluetooth mesh (docs/bluetooth-mesh.md). Touching it starts it; it
     * stays inert on a platform with no radio and while the active identity has it off.
     */
    val mesh: mobi.giza.compose.mesh.MeshRuntime by lazy {
        mobi.giza.compose.mesh.MeshRuntime(
            database = auxDatabaseManager.auxDatabase,
            repository = nostrRepository,
            activeIdentity = activeIdentity,
            radioFactory = { mobi.giza.compose.mesh.engine.platformMeshRadio(gizaGlobal.platformContext) },
            keyStore = object : mobi.giza.compose.mesh.MeshKeyStateStore {
                override fun load(profile: String) = mobi.giza.compose.mesh.identity.MeshIdentityStore.load(phoenixGlobal, profile)
                override fun save(profile: String, state: mobi.giza.compose.mesh.identity.MeshKeyState) =
                    mobi.giza.compose.mesh.identity.MeshIdentityStore.write(phoenixGlobal, profile, state)
            },
            scope = ioScope,
            publish = { event, relays ->
                // A nearby contact's event, on the relays its sender named (docs/bluetooth-mesh.md, D10).
                kotlinx.coroutines.withTimeoutOrNull(mobi.giza.compose.network.relays.RelayPool.PUBLISH_TIMEOUT.toLong()) {
                    synchronization.relaysSocketManager.publishEvent(event, relays)
                        .take(relays.size)
                        .firstOrNull { it.error == null && (it.result as? mobi.giza.compose.network.sockets.NostrIncomingMessage.OkMessage)?.success == true }
                } != null
            },
            bitchatRelays = mobi.giza.compose.mesh.bitchat.SocketBitchatRelays(synchronization.relaysSocketManager),
            dmRelays = { mobi.giza.compose.nostr.Relays.DefaultDMRelayList.map { it.url } },
            retentionSeconds = { mobi.giza.compose.database.repository.DisappearingSettingsStore(auxDatabaseManager.auxDatabase).defaultFor(it) },
        )
    }

    val meshSettings: mobi.giza.compose.mesh.MeshSettingsStore by lazy {
        mobi.giza.compose.mesh.MeshSettingsStore(auxDatabaseManager.auxDatabase)
    }

    val calling: Job by lazy {
        ioScope.launch {
            // Apart, so a ringer that fails never takes calls down with it.
            supervisorScope {
                launch { calls.run(activeIdentity) }
                launch {
                    try {
                        mobi.giza.compose.calls.platformCallRinger(gizaGlobal.platformContext)
                            .follow(calls, titleOf = ::callTitle, strings = { presentation.callStrings() })
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        Logger.withTag("GizaRuntime").e(throwable = e) { "The call ringer stopped" }
                    }
                }
            }
        }
    }

    /**
     * What a file in chat leaves behind when its message expires or its seeding ends
     * (docs/p2p-media-webtorrent.md, Phase 7), swept on the disappearing-messages clock: the
     * torrent the engine runs, the ciphertext it seeds and the decrypted file, this device's
     * Blossom copies, and the rows.
     */
    private val attachmentSweeper: mobi.giza.compose.nostr.media.AttachmentSweeper by lazy {
        val uploader = mobi.giza.compose.nostr.media.BlossomUploader(blossomHttp)
        mobi.giza.compose.nostr.media.AttachmentSweeper(
            attachments = auxDatabaseManager.auxDatabase.chatAttachmentDao(),
            directory = media.directory,
            deleteFile = { path -> okio.FileSystem.SYSTEM.delete(with(okio.Path.Companion) { path.toPath() }, mustExist = false) },
            deleteBlossom = uploader::delete,
            stopTorrent = media::stopTorrent,
            listFiles = { dir ->
                val path = with(okio.Path.Companion) { dir.toPath() }
                okio.FileSystem.SYSTEM.listOrNull(path).orEmpty().mapNotNull { file ->
                    val modified = okio.FileSystem.SYSTEM.metadataOrNull(file)?.takeIf { it.isRegularFile }?.lastModifiedAtMillis
                    modified?.let { file.toString() to it }
                }
            },
            cleanups = auxDatabaseManager.auxDatabase.mediaCleanupDao(),
            torrents = auxDatabaseManager.auxDatabase.torrentCleanupDao(),
        )
    }

    /**
     * One bounded sync while off screen, run by the platform's scheduler: WorkManager, a
     * BGTaskScheduler task. docs/notifications-and-background-sync.md, Phase 9.
     */
    val backgroundSync: BackgroundSyncPass by lazy {
        BackgroundSyncPass(
            activeIdentity = activeIdentity,
            transitionIdentity = ::transitionActiveIdentity,
            compareAndTransitionIdentity = ::compareAndTransitionActiveIdentity,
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

        /** Where files in chat are kept, under the app's own storage. */
        private const val MEDIA_DIRECTORY = "media"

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

/** Serializes identity/opt-in transitions so `activeIdentity` never skews from `GizaDatabase`'s active `MarmotEngine` slot. */
@OptIn(ExperimentalAtomicApi::class)
internal class IdentityTransitionCoordinator(
    private val activeIdentity: MutableStateFlow<Identity?>,
    private val databaseProvider: () -> GizaDatabase,
    private val loadInitialOptIns: (() -> Set<String>)? = null,
    private val persistOptIn: ((String, Boolean) -> Unit)? = null,
    private val engineFactory: (owner: String, identity: Identity, database: GizaDatabase) -> MarmotEngine,
) {
    private val transitionLock = PlatformLock()
    private val deviceGroupOptIns = AtomicReference<Set<String>>(emptySet())
    private var optInsHydrated = false
    private val _optInPublicKeys = MutableStateFlow<Set<String>>(emptySet())
    val optInPublicKeys: StateFlow<Set<String>> = _optInPublicKeys.asStateFlow()
    private val _activeDeviceGroupRouter = MutableStateFlow<DeviceGroupRouter?>(null)
    val activeDeviceGroupRouter: StateFlow<DeviceGroupRouter?> = _activeDeviceGroupRouter.asStateFlow()
    internal var onSlotPreparedForTest: (() -> Unit)? = null

    private fun ensureOptInsLoadedLocked(): Set<String> {
        if (!optInsHydrated) {
            val loaded = loadInitialOptIns?.invoke()?.map { it.lowercase() }?.toSet().orEmpty()
            while (true) {
                val current = deviceGroupOptIns.load()
                val merged = current + loaded
                if (deviceGroupOptIns.compareAndSet(current, merged)) {
                    _optInPublicKeys.value = merged
                    break
                }
            }
            optInsHydrated = true
        }
        return deviceGroupOptIns.load()
    }

    fun isDeviceGroupOptedIn(publicKey: String): Boolean =
        transitionLock.withLock {
            publicKey.lowercase() in ensureOptInsLoadedLocked()
        }

    fun setDeviceGroupOptIn(publicKey: String, enabled: Boolean) {
        val normalized = publicKey.lowercase()
        transitionLock.withLock {
            val current = ensureOptInsLoadedLocked()
            if (enabled) {
                val active = activeIdentity.value
                if (active != null && active.nostrPublicKey.equals(normalized, ignoreCase = true)) {
                    check(active.supportsDeviceGroups) {
                        "Device groups require a signing identity"
                    }
                }
            }
            persistOptIn?.invoke(normalized, enabled)
            val updated = if (enabled) current + normalized else current - normalized
            deviceGroupOptIns.store(updated)
            _optInPublicKeys.value = updated
            transitionActiveIdentityLocked(activeIdentity.value)
        }
    }

    fun transitionActiveIdentity(identity: Identity?) {
        transitionLock.withLock {
            transitionActiveIdentityLocked(identity)
        }
    }

    fun compareAndTransitionActiveIdentity(expected: Identity?, next: Identity?): Boolean =
        transitionLock.withLock {
            if (activeIdentity.value != expected) return@withLock false
            transitionActiveIdentityLocked(next)
            true
        }

    private fun transitionActiveIdentityLocked(identity: Identity?) {
        val optedIn = ensureOptInsLoadedLocked()
        val owner = identity?.nostrPublicKey?.takeIf {
            it.lowercase() in optedIn && identity.supportsDeviceGroups
        }
        val factory: ((GizaDatabase) -> MarmotEngine)? = if (owner != null && identity != null) {
            { database -> engineFactory(owner, identity, database) }
        } else {
            null
        }
        val database = databaseProvider()
        database.prepareMarmotEngineForIdentity(
            deviceGroupOwner = owner,
            identityToken = identity.takeIf { owner != null },
            factory = factory,
        )
        onSlotPreparedForTest?.invoke()
        activeIdentity.value = identity
        _activeDeviceGroupRouter.value = if (owner != null) database.marmotEngine.deviceGroupRouter else null
        // Signs the classical half of each refreshed leaf's `0x8011` proof
        // (docs/post-quantum-ciphersuites.md, Phase 1).
        database.marmotEngine.accountSigner = identity?.signer
        if (identity != null && identity.canSign) {
            database.marmotEngine.scheduleLeafCapabilityRefreshPump(identity.nostrPublicKey)
        }
    }
}
