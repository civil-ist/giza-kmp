package mobi.giza.compose.ui.view.model

import mobi.giza.compose.managers.SynchronizationEngine
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room3.Room
import com.vitorpamplona.marmot.MarmotWelcomeSender
import com.vitorpamplona.marmot.client.MarmotManager
import com.vitorpamplona.marmot.client.MarmotPublisher
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.utils.preferences.InternalPrefs
import fr.acinq.phoenix.utils.preferences.UserPrefs
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.MarmotKeyPackage
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.Relay
import mobi.giza.compose.database.model.SynchronizeNostrEventRequest
import mobi.giza.compose.database.model.types.SynchronizationFilter
import mobi.giza.compose.database.repository.DatabaseChatRepository
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.IdentityKind
import mobi.giza.compose.identity.toWalletId
import mobi.giza.compose.managers.DeviceGroupDelivery
import mobi.giza.compose.managers.DeviceGroupRouter
import mobi.giza.compose.managers.DeviceGroupStores
import mobi.giza.compose.managers.MarmotEngine
import mobi.giza.compose.network.sockets.NostrIncomingMessage
import mobi.giza.compose.network.sockets.NostrSocketClient
import mobi.giza.compose.network.sockets.NostrSocketClientFactory
import mobi.giza.compose.network.sockets.SocketConnectionClosedCallback
import mobi.giza.compose.network.sockets.SocketConnectionOpenedCallback
import mobi.giza.compose.network.sockets.SocketConnectionReopenedCallback
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.repository.RelayRepository
import okio.Path.Companion.toPath
import org.junit.Rule
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalEncodingApi::class)
class DeviceGroupSyncRetryJvmTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val databases = mutableListOf<GizaDatabase>()
    private val vmJob = SupervisorJob()
    private val repoJob = SupervisorJob()
    private val vmScope = CoroutineScope(vmJob + Dispatchers.IO)
    private val repoScope = CoroutineScope(repoJob + Dispatchers.IO)

    @AfterTest
    fun tearDown() {
        vmJob.cancel()
        repoJob.cancel()
        runBlocking {
            vmJob.join()
            repoJob.join()
        }
        databases.forEach { it.close() }
    }

    private fun prefsStore(name: String) = PreferenceDataStoreFactory.createWithPath {
        temporaryFolder.newFolder().resolve("$name.preferences_pb").path.toPath()
    }

    private fun signingIdentity(key: KeyPair, name: String): Identity {
        val priv = PrivateKey(ByteVector32(checkNotNull(key.privKey)))
        return Identity.signing(
            id = priv.publicKey().xOnly().toWalletId(),
            kind = IdentityKind.NostrSecret,
            nostrPrivateKey = priv,
            userPrefs = UserPrefs(prefsStore("$name-user")),
            internalPrefs = InternalPrefs(prefsStore("$name-internal")),
        )
    }

    private class PendingLinkScenario(
        val account: KeyPair,
        val owner: String,
        val relay: NormalizedRelayUrl,
        val dbC: GizaDatabase,
        val routerC: DeviceGroupRouter,
        val storesC: DeviceGroupStores,
        val nostrEventC: NostrEvent,
    )

    private suspend fun setupPendingLinkScenario(relayUrl: String): PendingLinkScenario {
        val account = KeyPair()
        val accountSigner = NostrSignerInternal(account)
        val owner = account.pubKey.toHexKey()
        val relay = NormalizedRelayUrl(relayUrl)
        val now = TimeUtils.now()

        val dbA = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>()).also { databases += it }
        val aAcked = mutableListOf<Event>()
        var isActiveA: () -> Boolean = { true }
        val storesA = DeviceGroupStores(dbA, owner) { isActiveA() }
        lateinit var managerA: MarmotManager
        val engineA = MarmotEngine(
            database = dbA,
            deviceStores = storesA,
            managerFactory = { store, obligations ->
                MarmotManager(
                    signer = accountSigner,
                    store = store,
                    messageStore = null,
                    keyPackageStore = storesA.keyPackageRotation,
                    publisher = MarmotPublisher { event, _ ->
                        aAcked += event
                        true
                    },
                    publishObligationStore = obligations,
                    deviceGroupConfig = storesA.config(listOf(relay.url)),
                ).also { managerA = it }
            },
        ).also { created -> isActiveA = { created.isActive } }
        val routerA = DeviceGroupRouter(engineA, dbA, engineA.manager!!.publisher, storesA) { now }
        engineA.ensureRestored()

        val dbC = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>()).also { databases += it }
        val cAcked = mutableListOf<Event>()
        lateinit var storesC: DeviceGroupStores
        dbC.prepareMarmotEngineForIdentity(
            deviceGroupOwner = owner,
            identityToken = Any(),
            factory = { database ->
                var isActiveC: () -> Boolean = { true }
                val s = DeviceGroupStores(database, owner) { isActiveC() }.also { storesC = it }
                MarmotEngine(
                    database = database,
                    deviceStores = s,
                    managerFactory = { store, obligations ->
                        MarmotManager(
                            signer = accountSigner,
                            store = store,
                            messageStore = null,
                            keyPackageStore = s.keyPackageRotation,
                            publisher = MarmotPublisher { event, _ ->
                                cAcked += event
                                true
                            },
                            publishObligationStore = obligations,
                            deviceGroupConfig = s.config(listOf(relay.url)),
                        )
                    },
                ).also { created -> isActiveC = { created.isActive } }
            },
        )
        dbC.marmotEngine.ensureRestored()
        val routerC = assertNotNull(dbC.marmotEngine.deviceGroupRouter)

        val sessionIdC = routerC.startPairing()
        val linkKpEventC = cAcked.filterIsInstance<KeyPackageEvent>().last()
        val linkKeyPackageC = KeyPackageUtils.decodeKeyPackage(Base64.decode(linkKpEventC.content))
        val profileEventId = owner.take(32).padEnd(64, 'c')
        dbA.nostrEventDao().upsert(
            NostrEvent(id = profileEventId, pubKey = owner, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)),
        )
        dbA.profileDao().upsert(
            Profile(publicKey = owner, userName = "dev", nostrEventId = profileEventId),
        )
        dbA.nostrEventDao().upsert(
            NostrEvent(
                id = linkKpEventC.id,
                pubKey = linkKpEventC.pubKey,
                kind = linkKpEventC.kind,
                tags = linkKpEventC.tags,
                content = linkKpEventC.content,
                sig = linkKpEventC.sig,
                createdAt = Instant.fromEpochSeconds(linkKpEventC.createdAt),
            ),
        )
        dbA.marmotKeyPackageDao().upsert(
            MarmotKeyPackage(
                id = linkKpEventC.id,
                publicKey = owner,
                tlsEncodedMarmotKeyPackage = Base64.decode(linkKpEventC.content),
            ),
        )
        assertTrue(routerA.onGiftWrap(cAcked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(routerC.onGiftWrap(aAcked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(routerA.onGiftWrap(cAcked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(routerA.confirmExistingDevice(sessionIdC))
        assertTrue(routerC.onGiftWrap(aAcked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(routerC.confirmNewDevice())
        val aAcksBeforeCWelcome = aAcked.size
        assertTrue(routerA.onGiftWrap(cAcked.last { it is GiftWrapEvent } as GiftWrapEvent))
        val c444Wrap = aAcked.drop(aAcksBeforeCWelcome).last { it is GiftWrapEvent } as GiftWrapEvent
        val inner444C = assertNotNull(DeviceGroupDelivery.unwrapWelcome(c444Wrap, accountSigner))
        val groupId = assertNotNull(managerA.deviceGroups?.deviceGroupNostrId())
        val pqWrapC = MarmotWelcomeSender(accountSigner).wrapWelcomeBytes(
            welcomeBytes = Base64.decode(inner444C.welcomeBase64()),
            recipientPubKey = owner,
            keyPackageEventId = linkKpEventC.id,
            relays = listOf(relay),
            nostrGroupId = groupId,
            keyPackage = linkKeyPackageC,
        ).giftWrapEvent

        val nostrEventC = NostrEvent(
            id = pqWrapC.id,
            pubKey = pqWrapC.pubKey,
            kind = pqWrapC.kind,
            tags = pqWrapC.tags,
            content = pqWrapC.content,
            sig = pqWrapC.sig,
            createdAt = Instant.fromEpochSeconds(pqWrapC.createdAt),
        )
        return PendingLinkScenario(
            account = account,
            owner = owner,
            relay = relay,
            dbC = dbC,
            routerC = routerC,
            storesC = storesC,
            nostrEventC = nostrEventC,
        )
    }

    private class ReplayingSocketClient(
        override val socketUrl: String,
        private val emitScope: CoroutineScope,
        private val deliveredEvent: NostrEvent,
        private val targetSubIds: Set<String>,
        private val onOpened: SocketConnectionOpenedCallback? = null,
        private val onTargetReq: (suspend (subId: String, emit: suspend (NostrIncomingMessage) -> Unit) -> Unit)? = null,
    ) : NostrSocketClient {
        private val _incomingMessages = MutableSharedFlow<NostrIncomingMessage>(extraBufferCapacity = 32)
        override val incomingMessages: SharedFlow<NostrIncomingMessage> = _incomingMessages.asSharedFlow()
        override var autoReconnect: Boolean = false
        val requestedSubIds = CopyOnWriteArrayList<String>()
        val requestedFiltersBySubId = ConcurrentHashMap<String, JsonArray>()

        override suspend fun close() = Unit
        override suspend fun ensureSocketConnectionOrThrow() {
            onOpened?.invoke(socketUrl)
        }

        override suspend fun sendMESSAGE(text: String, ensureSessionBeforeSend: Boolean) {
            val arr = runCatching { Json.parseToJsonElement(text).jsonArray }.getOrNull() ?: return
            if (arr.getOrNull(0)?.jsonPrimitive?.content != "REQ") return
            val subId = arr.getOrNull(1)?.jsonPrimitive?.content ?: return
            requestedSubIds.add(subId)
            requestedFiltersBySubId[subId] = arr
            if (subId in targetSubIds || subId.startsWith("dg-retry:")) {
                emitScope.launch {
                    _incomingMessages.subscriptionCount.first { it > 0 }
                    delay(10)
                    if (onTargetReq != null) {
                        onTargetReq.invoke(subId) { _incomingMessages.emit(it) }
                    } else {
                        _incomingMessages.emit(NostrIncomingMessage.EventMessage(subId, deliveredEvent))
                        _incomingMessages.emit(NostrIncomingMessage.EoseMessage(subId))
                    }
                }
            } else if (subId.startsWith("live-")) {
                emitScope.launch {
                    _incomingMessages.subscriptionCount.first { it > 0 }
                    delay(10)
                    _incomingMessages.emit(NostrIncomingMessage.EoseMessage(subId))
                }
            }
        }

        override suspend fun sendAUTH(signedEvent: JsonObject) = Unit
        override suspend fun sendCLOSE(subscriptionId: String) = Unit
        override suspend fun sendCOUNT(data: JsonObject): String = "unused"
        override suspend fun sendEVENT(signedEvent: JsonObject) = Unit
        override suspend fun sendREQ(subscriptionId: String, data: JsonObject) = Unit
    }

    private fun startSyncViewModel(
        scenario: PendingLinkScenario,
        name: String,
        initialReqId: String,
        retryDelay: (Int) -> kotlin.time.Duration = { 5.milliseconds },
        inMemoryRetryDelay: (Int) -> kotlin.time.Duration = { 200.milliseconds },
        targetVmScope: CoroutineScope = vmScope,
        targetRepoScope: CoroutineScope = repoScope,
        clientsByUrl: ConcurrentHashMap<String, ReplayingSocketClient> = ConcurrentHashMap(),
        activeIdentity: MutableStateFlow<Identity?> = MutableStateFlow(signingIdentity(scenario.account, name)),
        onTargetReq: (suspend (subId: String, emit: suspend (NostrIncomingMessage) -> Unit) -> Unit)? = null,
        onRepoCreated: (DatabaseNostrRepository) -> Unit = {},
    ): Pair<DatabaseNostrRepository, ConcurrentHashMap<String, ReplayingSocketClient>> {
        val relayRepository = object : RelayRepository {
            override suspend fun observePublicKeyRelays(publicKey: String): Flow<List<Relay>> = flow {
                emit(listOf(Relay(publicKey = scenario.owner, type = "user", url = scenario.relay.url, read = true, write = true)))
            }
        }
        val socketFactory = object : NostrSocketClientFactory {
            override fun create(
                wssUrl: String,
                incomingCompressionEnabled: Boolean,
                onSocketConnectionOpened: SocketConnectionOpenedCallback?,
                onSocketConnectionClosed: SocketConnectionClosedCallback?,
                onSocketConnectionReopened: SocketConnectionReopenedCallback?,
            ): NostrSocketClient = ReplayingSocketClient(
                socketUrl = wssUrl,
                emitScope = targetVmScope,
                deliveredEvent = scenario.nostrEventC,
                targetSubIds = setOf(initialReqId),
                onOpened = onSocketConnectionOpened,
                onTargetReq = onTargetReq,
            ).also {
                clientsByUrl[wssUrl] = it
                onSocketConnectionOpened?.invoke(wssUrl)
            }
        }
        val nostrRepository = DatabaseNostrRepository(scenario.dbC, targetRepoScope, activeIdentity).apply {
            deferredInMemoryRetryDelayForTest = inMemoryRetryDelay
            onRepoCreated(this)
        }
        val chatRepository = DatabaseChatRepository(scenario.dbC, targetRepoScope, activeIdentity)
        SynchronizationEngine(
            activeIdentityStateFlow = activeIdentity,
            nostrRepository = nostrRepository,
            chatRepository = chatRepository,
            relayRepository = relayRepository,
            scope = targetVmScope,
            nostrSocketClientFactory = socketFactory,
            deviceGroupRetryDelay = retryDelay,
        )
        return nostrRepository to clientsByUrl
    }

    @Test
    fun `deferRetry durably survives SynchronizationEngine sent-to-EOSE completion and retries via pump`() = runBlocking {
        val scenario = setupPendingLinkScenario("wss://dg-sync-retry.invalid")
        scenario.storesC.beforeTrustSaveHookForTest = {
            scenario.storesC.beforeTrustSaveHookForTest = null
            error("transient sqlite write error")
        }
        scenario.storesC.beforeInboundWelcomeSaveHookForTest = {
            scenario.storesC.beforeInboundWelcomeSaveHookForTest = null
            error("disk full retaining inbound welcome")
        }

        val initialReqId = "initial-sync-pq-welcome"
        val (_, clientsByUrl) = startSyncViewModel(scenario, "device-c", initialReqId)

        scenario.dbC.synchronizeNostrEventRequestDao().insert(
            listOf(
                SynchronizeNostrEventRequest(
                    id = initialReqId,
                    purpose = "deviceGroupTest",
                    relayURL = scenario.relay.url,
                    level = 0,
                    synchronizationFilters = arrayOf(SynchronizationFilter(ids = arrayOf(scenario.nostrEventC.id))),
                    ownerPublicKey = scenario.owner,
                ),
            ),
        )

        withTimeout(15_000) {
            while (true) {
                val rows = scenario.dbC.synchronizeNostrEventRequestDao().getAll()
                val initialStatus = rows.singleOrNull { it.id == initialReqId }?.status
                val retryRow = rows.singleOrNull { it.id.startsWith("dg-retry:1:") }
                if (initialStatus == "complete" &&
                    retryRow?.status == "processed" &&
                    scenario.routerC.state.value.isLinked
                ) {
                    break
                }
                delay(25)
            }
        }

        val client = assertNotNull(clientsByUrl[scenario.relay.url])
        assertTrue(initialReqId in client.requestedSubIds)
        val retrySubId = scenario.dbC.synchronizeNostrEventRequestDao().getAll().single { it.id.startsWith("dg-retry:1:") }.id
        assertTrue(retrySubId in client.requestedSubIds)
        val retryFilterText = client.requestedFiltersBySubId[retrySubId].toString()
        assertTrue(scenario.nostrEventC.id in retryFilterText)
        assertEquals(null, scenario.dbC.nostrEventDao().getNostrEventById(scenario.nostrEventC.id))
        assertTrue(scenario.storesC.loadPendingInboundLinkWelcomes().isEmpty())
        assertTrue(scenario.dbC.synchronizeNostrEventRequestDao().getAll().none { it.status == "pending" })
    }

    @Test
    fun `retryRowInsertFailureDoesNotCompleteSentRequestOnEoseAndRecovers`() = runBlocking {
        // Case A: retry-row insert fails once while resetSentToPending succeeds on EOSE.
        val scenarioA = setupPendingLinkScenario("wss://dg-insert-fail-a.invalid")
        val initialReqIdA = "initial-sync-insert-fail-a"
        val (repoA, clientsA) = startSyncViewModel(scenarioA, "device-c-a", initialReqIdA)
        val completedStatusesObserved = CopyOnWriteArrayList<String>()

        scenarioA.storesC.beforeTrustSaveHookForTest = {
            scenarioA.storesC.beforeTrustSaveHookForTest = null
            error("transient sqlite write error")
        }
        scenarioA.storesC.beforeInboundWelcomeSaveHookForTest = {
            scenarioA.storesC.beforeInboundWelcomeSaveHookForTest = null
            error("disk full retaining inbound welcome")
        }
        repoA.beforeDeferredSyncInsertHookForTest = {
            repoA.beforeDeferredSyncInsertHookForTest = null
            error("sqlite full on dg-retry insert")
        }

        scenarioA.dbC.synchronizeNostrEventRequestDao().insert(
            listOf(
                SynchronizeNostrEventRequest(
                    id = initialReqIdA,
                    purpose = "deviceGroupTest",
                    relayURL = scenarioA.relay.url,
                    level = 0,
                    synchronizationFilters = arrayOf(SynchronizationFilter(ids = arrayOf(scenarioA.nostrEventC.id))),
                    ownerPublicKey = scenarioA.owner,
                ),
            ),
        )

        withTimeout(15_000) {
            while (true) {
                val rows = scenarioA.dbC.synchronizeNostrEventRequestDao().getAll()
                val req = rows.singleOrNull { it.id == initialReqIdA }
                req?.status?.let { completedStatusesObserved += it }
                if (req?.status == "processed" && scenarioA.routerC.state.value.isLinked) break
                delay(15)
            }
        }
        assertFalse("complete" in completedStatusesObserved)
        val clientA = assertNotNull(clientsA[scenarioA.relay.url])
        assertTrue(clientA.requestedSubIds.count { it == initialReqIdA } >= 2)

        // Case B: both retry-row insert AND EOSE resetSentToPending fail; request never becomes
        // complete and backed-off in-memory flusher recovers once storage clears.
        val scenarioB = setupPendingLinkScenario("wss://dg-insert-fail-b.invalid")
        val initialReqIdB = "initial-sync-insert-fail-b"
        val (repoB, _) = startSyncViewModel(
            scenario = scenarioB,
            name = "device-c-b",
            initialReqId = initialReqIdB,
            inMemoryRetryDelay = { 400.milliseconds },
        )
        scenarioB.storesC.beforeTrustSaveHookForTest = {
            error("transient sqlite write error")
        }
        scenarioB.storesC.beforeInboundWelcomeSaveHookForTest = {
            error("disk full retaining inbound welcome")
        }
        repoB.beforeDeferredSyncInsertHookForTest = {
            error("sqlite full on dg-retry insert")
        }
        repoB.beforeDeferredSyncResetHookForTest = {
            error("sqlite full on resetSentToPending")
        }

        scenarioB.dbC.synchronizeNostrEventRequestDao().insert(
            listOf(
                SynchronizeNostrEventRequest(
                    id = initialReqIdB,
                    purpose = "deviceGroupTest",
                    relayURL = scenarioB.relay.url,
                    level = 0,
                    synchronizationFilters = arrayOf(SynchronizationFilter(ids = arrayOf(scenarioB.nostrEventC.id))),
                    ownerPublicKey = scenarioB.owner,
                ),
            ),
        )

        // Wait until first EOSE has fired and storage is still failing: must NEVER be "complete".
        delay(150)
        val stuckStatus = scenarioB.dbC.synchronizeNostrEventRequestDao().getAll().single { it.id == initialReqIdB }.status
        assertEquals("sent", stuckStatus)
        assertFalse(scenarioB.routerC.state.value.isLinked)

        // Clear all failures; the backed-off in-memory recovery flusher completes linking.
        scenarioB.storesC.beforeTrustSaveHookForTest = null
        scenarioB.storesC.beforeInboundWelcomeSaveHookForTest = null
        repoB.beforeDeferredSyncInsertHookForTest = null
        repoB.beforeDeferredSyncResetHookForTest = null

        withTimeout(15_000) {
            while (true) {
                val status = scenarioB.dbC.synchronizeNostrEventRequestDao().getAll()
                    .singleOrNull { it.id == initialReqIdB }?.status
                if (scenarioB.routerC.state.value.isLinked && status == "processed") break
                delay(20)
            }
        }
        val finalRowB = scenarioB.dbC.synchronizeNostrEventRequestDao().getAll().single { it.id == initialReqIdB }
        assertEquals("processed", finalRowB.status)
        assertEquals(null, scenarioB.dbC.nostrEventDao().getNostrEventById(scenarioB.nostrEventC.id))
    }

    @Test
    fun `sixConsecutiveDeferredFailuresDoNotDropWelcomeAndLiveRedeliveryDeduplicates`() = runBlocking {
        val scenario = setupPendingLinkScenario("wss://dg-six-retries.invalid")
        val remainingFailures = AtomicInteger(6)
        scenario.storesC.beforeTrustSaveHookForTest = {
            if (remainingFailures.get() > 0) error("transient trust failure #${remainingFailures.get()}")
        }
        scenario.storesC.beforeInboundWelcomeSaveHookForTest = {
            if (remainingFailures.getAndDecrement() > 0) error("transient retention failure")
        }

        val observedBackoffAttempts = CopyOnWriteArrayList<Int>()
        val initialReqId = "initial-sync-six-failures"
        val (repo, _) = startSyncViewModel(
            scenario = scenario,
            name = "device-c-six",
            initialReqId = initialReqId,
            retryDelay = { attempt ->
                observedBackoffAttempts += attempt
                5.milliseconds
            },
        )

        scenario.dbC.synchronizeNostrEventRequestDao().insert(
            listOf(
                SynchronizeNostrEventRequest(
                    id = initialReqId,
                    purpose = "deviceGroupTest",
                    relayURL = scenario.relay.url,
                    level = 0,
                    synchronizationFilters = arrayOf(SynchronizationFilter(ids = arrayOf(scenario.nostrEventC.id))),
                    ownerPublicKey = scenario.owner,
                ),
            ),
        )

        withTimeout(15_000) {
            while (!scenario.routerC.state.value.isLinked) {
                delay(25)
            }
        }

        val rows = scenario.dbC.synchronizeNostrEventRequestDao().getAll()
        assertEquals(listOf(1, 2, 3, 4, 5, 6), observedBackoffAttempts.toList())
        assertTrue(rows.any { it.id.startsWith("dg-retry:6:${scenario.nostrEventC.id}:") && it.status == "processed" })
        assertTrue(rows.none { it.status == "pending" })

        // Verify repeated live-ingress DEFER_RETRY deduplicates to one active dg-retry row, and
        // requeueStaleDeviceGroupSyncRequests resurrects interrupted sent dg-retry rows only.
        val scenarioD = setupPendingLinkScenario("wss://dg-live-dedup.invalid")
        val repoScopeD = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val repoD = DatabaseNostrRepository(scenarioD.dbC, repoScopeD, MutableStateFlow(null))
            scenarioD.storesC.beforeTrustSaveHookForTest = { error("trust outage") }
            scenarioD.storesC.beforeInboundWelcomeSaveHookForTest = { error("retention outage") }
            repeat(3) {
                repoD.saveNostrEvent(
                    nostrEvent = scenarioD.nostrEventC,
                    relayURL = scenarioD.relay.url,
                    synchronizationRelayURLs = listOf(scenarioD.relay.url),
                    level = 0,
                    activeKeyPair = scenarioD.account,
                )
            }
            val activeRetries = scenarioD.dbC.synchronizeNostrEventRequestDao().getAll()
                .filter { it.id.startsWith("dg-retry:1:${scenarioD.nostrEventC.id}:") }
            assertEquals(1, activeRetries.size)

            val retryRow = activeRetries.single()
            repoD.synchronizeNostrEventRequestProcessed(retryRow)
            scenarioD.dbC.synchronizeNostrEventRequestDao().insert(
                listOf(
                    SynchronizeNostrEventRequest(
                        id = "unrelated-sent-sync",
                        purpose = "profile",
                        status = "sent",
                        relayURL = scenarioD.relay.url,
                        level = 0,
                        synchronizationFilters = emptyArray(),
                        ownerPublicKey = scenarioD.owner,
                    ),
                    SynchronizeNostrEventRequest(
                        id = "already-processed-sync",
                        purpose = "profile",
                        status = "processed",
                        relayURL = scenarioD.relay.url,
                        level = 0,
                        synchronizationFilters = emptyArray(),
                        ownerPublicKey = scenarioD.owner,
                    ),
                ),
            )
            assertEquals(2, repoD.requeueStaleSentSynchronizeNostrEventRequests())
            val afterReset = scenarioD.dbC.synchronizeNostrEventRequestDao().getAll()
            assertEquals("pending", afterReset.single { it.id == retryRow.id }.status)
            assertEquals("pending", afterReset.single { it.id == "unrelated-sent-sync" }.status)
            assertEquals("processed", afterReset.single { it.id == "already-processed-sync" }.status)
        } finally {
            repoScopeD.cancel()
        }
    }

    @Test
    fun `coldRestartAfterDualInsertAndResetFailureResurrectsOriginalSentRequestAndJoins`() = runBlocking {
        val scenario = setupPendingLinkScenario("wss://dg-restart-sent.invalid")
        val initialReqId = "initial-sync-restart-sent"
        val scope1Vm = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scope1Repo = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val (repo1, _) = startSyncViewModel(
                scenario = scenario,
                name = "device-c-restart-1",
                initialReqId = initialReqId,
                inMemoryRetryDelay = { 60_000.milliseconds },
                targetVmScope = scope1Vm,
                targetRepoScope = scope1Repo,
            )
            scenario.storesC.beforeTrustSaveHookForTest = { error("trust outage") }
            scenario.storesC.beforeInboundWelcomeSaveHookForTest = { error("retention outage") }
            repo1.beforeDeferredSyncInsertHookForTest = { error("insert outage") }
            repo1.beforeDeferredSyncResetHookForTest = { error("reset outage") }

            scenario.dbC.synchronizeNostrEventRequestDao().insert(
                listOf(
                    SynchronizeNostrEventRequest(
                        id = initialReqId,
                        purpose = "deviceGroupTest",
                        relayURL = scenario.relay.url,
                        level = 0,
                        synchronizationFilters = arrayOf(SynchronizationFilter(ids = arrayOf(scenario.nostrEventC.id))),
                        ownerPublicKey = scenario.owner,
                    ),
                ),
            )
            delay(150)
            assertEquals(
                "sent",
                scenario.dbC.synchronizeNostrEventRequestDao().getAll().single { it.id == initialReqId }.status,
            )
            assertFalse(scenario.routerC.state.value.isLinked)
        } finally {
            // Simulate process death before any in-memory flusher recovers.
            scope1Vm.cancel()
            scope1Repo.cancel()
        }

        scenario.storesC.beforeTrustSaveHookForTest = null
        scenario.storesC.beforeInboundWelcomeSaveHookForTest = null

        val (_, clients2) = startSyncViewModel(scenario, "device-c-restart-2", initialReqId)
        withTimeout(15_000) {
            while (true) {
                val status = scenario.dbC.synchronizeNostrEventRequestDao().getAll()
                    .singleOrNull { it.id == initialReqId }?.status
                if (scenario.routerC.state.value.isLinked && status == "processed") break
                delay(20)
            }
        }
        assertEquals(
            "processed",
            scenario.dbC.synchronizeNostrEventRequestDao().getAll().single { it.id == initialReqId }.status,
        )
        assertTrue(initialReqId in assertNotNull(clients2[scenario.relay.url]).requestedSubIds)
        assertEquals(null, scenario.dbC.nostrEventDao().getNostrEventById(scenario.nostrEventC.id))
    }

    @Test
    fun `unpersistedAndInMemoryDeferredTrackingDoesNotEvictUnresolvedEntries`() = runBlocking {
        val scenario = setupPendingLinkScenario("wss://dg-no-evict.invalid")
        val overflowScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val repo = DatabaseNostrRepository(scenario.dbC, overflowScope, MutableStateFlow(null)).apply {
                deferredInMemoryRetryDelayForTest = { 60_000.milliseconds }
                beforeDeferredSyncInsertHookForTest = { error("sqlite insert outage") }
            }
            scenario.storesC.beforeTrustSaveHookForTest = { error("trust outage") }
            scenario.storesC.beforeInboundWelcomeSaveHookForTest = { error("retention outage") }

            val firstReq = SynchronizeNostrEventRequest(
                id = "overflow-req-0",
                purpose = "deviceGroupTest",
                status = "sent",
                relayURL = scenario.relay.url,
                level = 0,
                synchronizationFilters = arrayOf(SynchronizationFilter(ids = arrayOf(scenario.nostrEventC.id))),
                ownerPublicKey = scenario.owner,
            )
            scenario.dbC.synchronizeNostrEventRequestDao().insert(listOf(firstReq))
            repo.saveNostrEvent(
                nostrEvent = scenario.nostrEventC,
                synchronizeNostrEventRequest = firstReq,
                synchronizationRelayURLs = listOf(scenario.relay.url),
                activeKeyPair = scenario.account,
            )

            // Record > 64 distinct unpersisted request IDs and > 16 distinct failing events; firstReq must never be evicted.
            for (i in 1..70) {
                val otherEvent = scenario.nostrEventC.copy(
                    id = i.toString(16).padStart(64, 'a'),
                )
                val req = firstReq.copy(
                    id = "overflow-req-$i",
                    synchronizationFilters = arrayOf(SynchronizationFilter(ids = arrayOf(otherEvent.id))),
                )
                repo.saveNostrEvent(
                    nostrEvent = otherEvent,
                    synchronizeNostrEventRequest = req,
                    synchronizationRelayURLs = listOf(scenario.relay.url),
                    activeKeyPair = scenario.account,
                )
            }

            repo.synchronizeNostrEventRequestCompleted(firstReq)
            assertEquals(
                "pending",
                scenario.dbC.synchronizeNostrEventRequestDao().getAll().single { it.id == firstReq.id }.status,
            )
        } finally {
            overflowScope.cancel()
        }
    }

    @Test
    fun `delayedEventHandlerPastEoseBlocksCompletionUntilDurableDisposition`() = runBlocking {
        val scenario = setupPendingLinkScenario("wss://dg-delayed-eose.invalid")
        val initialReqId = "initial-sync-delayed-eose"
        val (repo, clientsByUrl) = startSyncViewModel(scenario, "device-c-delayed", initialReqId)

        val handlerStarted = CompletableDeferred<Unit>()
        val releaseHandler = CompletableDeferred<Unit>()
        var failOnce = true
        repo.onBeforeRouteDeviceGroupEventForTest = { event ->
            if (event.id == scenario.nostrEventC.id && failOnce) {
                failOnce = false
                handlerStarted.complete(Unit)
                releaseHandler.await()
            }
        }
        scenario.storesC.beforeTrustSaveHookForTest = {
            scenario.storesC.beforeTrustSaveHookForTest = null
            error("transient trust failure")
        }
        scenario.storesC.beforeInboundWelcomeSaveHookForTest = {
            scenario.storesC.beforeInboundWelcomeSaveHookForTest = null
            error("retention failure")
        }
        repo.beforeDeferredSyncInsertHookForTest = {
            repo.beforeDeferredSyncInsertHookForTest = null
            error("insert failure")
        }

        scenario.dbC.synchronizeNostrEventRequestDao().insert(
            listOf(
                SynchronizeNostrEventRequest(
                    id = initialReqId,
                    purpose = "deviceGroupTest",
                    relayURL = scenario.relay.url,
                    level = 0,
                    synchronizationFilters = arrayOf(SynchronizationFilter(ids = arrayOf(scenario.nostrEventC.id))),
                    ownerPublicKey = scenario.owner,
                ),
            ),
        )

        withTimeout(10_000) {
            handlerStarted.await()
        }
        // EOSE has been emitted right behind EventMessage, yet the delayed handler blocks completion past EOSE.
        delay(200)
        assertEquals(
            "sent",
            scenario.dbC.synchronizeNostrEventRequestDao().getAll().single { it.id == initialReqId }.status,
        )

        releaseHandler.complete(Unit)
        withTimeout(15_000) {
            while (true) {
                val status = scenario.dbC.synchronizeNostrEventRequestDao().getAll()
                    .singleOrNull { it.id == initialReqId }?.status
                if (scenario.routerC.state.value.isLinked && status == "processed") break
                delay(20)
            }
        }
        assertEquals(
            "processed",
            scenario.dbC.synchronizeNostrEventRequestDao().getAll().single { it.id == initialReqId }.status,
        )
        assertTrue(assertNotNull(clientsByUrl[scenario.relay.url]).requestedSubIds.count { it == initialReqId } >= 2)
    }

    @Test
    fun `unresolvedDeviceGroupRetryAdvancesOnEmptyEoseAndClosedAndResetsOnBackoffCancel`() = runBlocking {
        val scenario = setupPendingLinkScenario("wss://dg-empty-closed-cancel.invalid")
        val retry1Id = "dg-retry:1:${scenario.nostrEventC.id}:001122334455"
        val firstVmJob = SupervisorJob()
        val firstVmScope = CoroutineScope(firstVmJob + Dispatchers.IO)
        val firstRepoJob = SupervisorJob()
        val firstRepoScope = CoroutineScope(firstRepoJob + Dispatchers.IO)
        val secondVmJob = SupervisorJob()
        val secondVmScope = CoroutineScope(secondVmJob + Dispatchers.IO)
        val secondRepoJob = SupervisorJob()
        val secondRepoScope = CoroutineScope(secondRepoJob + Dispatchers.IO)
        val attempt3EnteredBackoff = CompletableDeferred<Unit>()
        try {
            val reqAttemptCounter = AtomicInteger(0)
            startSyncViewModel(
                scenario = scenario,
                name = "device-c-unresolved-1",
                initialReqId = "unused-initial",
                retryDelay = { attempt ->
                    if (attempt >= 3) {
                        attempt3EnteredBackoff.complete(Unit)
                        60_000.milliseconds
                    } else {
                        5.milliseconds
                    }
                },
                targetVmScope = firstVmScope,
                targetRepoScope = firstRepoScope,
                onTargetReq = { subId, emit ->
                    when (reqAttemptCounter.incrementAndGet()) {
                        1 -> emit(NostrIncomingMessage.EoseMessage(subId))
                        else -> emit(NostrIncomingMessage.ClosedMessage(subId, "error: rate-limited"))
                    }
                },
            )

            scenario.dbC.synchronizeNostrEventRequestDao().insert(
                listOf(
                    SynchronizeNostrEventRequest(
                        id = retry1Id,
                        purpose = "deviceGroupTest",
                        relayURL = scenario.relay.url,
                        level = 0,
                        synchronizationFilters = arrayOf(SynchronizationFilter(ids = arrayOf(scenario.nostrEventC.id))),
                        ownerPublicKey = scenario.owner,
                    ),
                ),
            )

            withTimeout(10_000) {
                attempt3EnteredBackoff.await()
            }
            // Wait until the pump marks dg-retry:3 as "sent" while sleeping in 60s backoff.
            withTimeout(10_000) {
                while (true) {
                    val hasSentAttempt3 = scenario.dbC.synchronizeNostrEventRequestDao().getAll().any {
                        DatabaseNostrRepository.parseDeviceGroupRetryAttempt(it.id) == 3 && it.status == "sent"
                    }
                    if (hasSentAttempt3) break
                    delay(10)
                }
            }

            firstVmJob.cancel()
            firstVmJob.join()
            firstRepoJob.cancel()
            firstRepoJob.join()

            val rowsAfterCancel = scenario.dbC.synchronizeNostrEventRequestDao().getAll()
                .filter { it.id.startsWith("dg-retry:") }
            val attempt1 = rowsAfterCancel.single { DatabaseNostrRepository.parseDeviceGroupRetryAttempt(it.id) == 1 }
            val attempt2 = rowsAfterCancel.single { DatabaseNostrRepository.parseDeviceGroupRetryAttempt(it.id) == 2 }
            val attempt3 = rowsAfterCancel.single { DatabaseNostrRepository.parseDeviceGroupRetryAttempt(it.id) == 3 }
            assertEquals("complete", attempt1.status)
            assertEquals("complete", attempt2.status)
            assertEquals("pending", attempt3.status)
            assertFalse(scenario.routerC.state.value.isLinked)

            // Restart VM: pending dg-retry:3 resumes, receives nostrEventC, and completes linking.
            startSyncViewModel(
                scenario = scenario,
                name = "device-c-unresolved-2",
                initialReqId = "unused-initial-2",
                retryDelay = { 5.milliseconds },
                targetVmScope = secondVmScope,
                targetRepoScope = secondRepoScope,
            )

            withTimeout(15_000) {
                while (true) {
                    val row3 = scenario.dbC.synchronizeNostrEventRequestDao().getById(attempt3.id)
                    if (scenario.routerC.state.value.isLinked && row3?.status == "processed") break
                    delay(15)
                }
            }
        } finally {
            firstVmScope.cancel()
            firstRepoScope.cancel()
            secondVmScope.cancel()
            secondRepoScope.cancel()
        }
    }

    @Test
    fun `failedStartupSyncRecoveryRetriesOnLaterIdentityActivation`() = runBlocking {
        val scenario = setupPendingLinkScenario("wss://dg-startup-requeue-retry.invalid")
        val staleReqId = "stale-sent-before-startup-failure"
        scenario.dbC.synchronizeNostrEventRequestDao().insert(
            listOf(
                SynchronizeNostrEventRequest(
                    id = staleReqId,
                    purpose = "deviceGroupTest",
                    status = "sent",
                    relayURL = scenario.relay.url,
                    level = 0,
                    synchronizationFilters = arrayOf(SynchronizationFilter(ids = arrayOf(scenario.nostrEventC.id))),
                    ownerPublicKey = scenario.owner,
                ),
            ),
        )

        val identityC = signingIdentity(scenario.account, "device-c-startup-requeue")
        val activeIdentity = MutableStateFlow<Identity?>(identityC)
        val requeueAttempts = AtomicInteger(0)
        val firstRequeueFailed = CompletableDeferred<Unit>()
        startSyncViewModel(
            scenario = scenario,
            name = "device-c-startup-requeue",
            initialReqId = staleReqId,
            activeIdentity = activeIdentity,
            onRepoCreated = { repo ->
                repo.beforeStaleSyncRequeueHookForTest = {
                    if (requeueAttempts.incrementAndGet() == 1) {
                        firstRequeueFailed.complete(Unit)
                        error("transient sqlite busy during startup requeue")
                    }
                }
            },
        )

        withTimeout(10_000) {
            firstRequeueFailed.await()
        }
        delay(100)
        assertEquals("sent", scenario.dbC.synchronizeNostrEventRequestDao().getById(staleReqId)?.status)
        assertFalse(scenario.routerC.state.value.isLinked)

        // Re-activate identity: because the first attempt threw, SynchronizationEngine must retry.
        activeIdentity.value = null
        delay(50)
        activeIdentity.value = identityC

        withTimeout(15_000) {
            while (true) {
                val status = scenario.dbC.synchronizeNostrEventRequestDao().getById(staleReqId)?.status
                if (scenario.routerC.state.value.isLinked && status == "processed") break
                delay(15)
            }
        }
        assertEquals(2, requeueAttempts.get())
    }

    @Test
    fun `inMemoryFlusherSurvivesRoutingExceptionAndRecoversSourceLessLiveEntry`() = runBlocking {
        val scenario = setupPendingLinkScenario("wss://dg-flusher-exception.invalid")
        val syntheticLiveScopeJob = SupervisorJob()
        val syntheticLiveScope = CoroutineScope(syntheticLiveScopeJob + Dispatchers.IO)
        try {
            val repo = DatabaseNostrRepository(scenario.dbC, syntheticLiveScope).apply {
                deferredInMemoryRetryDelayForTest = { 100.milliseconds }
            }

            // Trigger DEFER_RETRY + DB insert failure via the truly source-less live saveNostrEvent overload.
            scenario.storesC.beforeTrustSaveHookForTest = {
                error("transient trust failure on live ingress")
            }
            scenario.storesC.beforeInboundWelcomeSaveHookForTest = {
                error("transient retention failure on live ingress")
            }
            repo.beforeDeferredSyncInsertHookForTest = {
                error("sqlite full during live ingress")
            }

            val flusherThrewOnce = CompletableDeferred<Unit>()
            val routeCalls = AtomicInteger(0)
            repo.onBeforeRouteDeviceGroupEventForTest = { event ->
                if (event.id == scenario.nostrEventC.id && routeCalls.incrementAndGet() == 2) {
                    flusherThrewOnce.complete(Unit)
                    error("unexpected routing exception on first flusher pass")
                }
            }

            repo.saveNostrEvent(
                nostrEvent = scenario.nostrEventC,
                relayURL = scenario.relay.url,
                synchronizationRelayURLs = listOf(scenario.relay.url),
                level = 0,
                activeKeyPair = scenario.account,
            )

            withTimeout(10_000) {
                flusherThrewOnce.await()
            }
            // Clear storage failures; the flusher must have survived pass #2's exception and link on pass #3.
            scenario.storesC.beforeTrustSaveHookForTest = null
            scenario.storesC.beforeInboundWelcomeSaveHookForTest = null
            repo.beforeDeferredSyncInsertHookForTest = null

            withTimeout(15_000) {
                while (!scenario.routerC.state.value.isLinked) {
                    delay(20)
                }
            }
            assertTrue(routeCalls.get() >= 3)
            assertEquals(null, scenario.dbC.nostrEventDao().getNostrEventById(scenario.nostrEventC.id))
        } finally {
            syntheticLiveScope.cancel()
        }
    }

    @Test
    fun `claimToWorkerCancellationResetsClaimedRowToPending`() = runBlocking {
        val scenario = setupPendingLinkScenario("wss://dg-claim-cancel.invalid")
        val reqId = "claim-cancel-sync"
        val firstVmJob = SupervisorJob()
        val firstVmScope = CoroutineScope(firstVmJob + Dispatchers.IO)
        val firstRepoJob = SupervisorJob()
        val firstRepoScope = CoroutineScope(firstRepoJob + Dispatchers.IO)
        val secondVmJob = SupervisorJob()
        val secondVmScope = CoroutineScope(secondVmJob + Dispatchers.IO)
        val secondRepoJob = SupervisorJob()
        val secondRepoScope = CoroutineScope(secondRepoJob + Dispatchers.IO)
        val cancelledRightAfterClaim = CompletableDeferred<Unit>()
        try {
            val identityC = signingIdentity(scenario.account, "device-c-claim-cancel")
            val activeIdentity = MutableStateFlow<Identity?>(identityC)
            val relayRepository = object : RelayRepository {
                override suspend fun observePublicKeyRelays(publicKey: String): Flow<List<Relay>> = flow {
                    emit(listOf(Relay(publicKey = scenario.owner, type = "user", url = scenario.relay.url, read = true, write = true)))
                }
            }
            val socketFactory = object : NostrSocketClientFactory {
                override fun create(
                    wssUrl: String,
                    incomingCompressionEnabled: Boolean,
                    onSocketConnectionOpened: SocketConnectionOpenedCallback?,
                    onSocketConnectionClosed: SocketConnectionClosedCallback?,
                    onSocketConnectionReopened: SocketConnectionReopenedCallback?,
                ): NostrSocketClient = ReplayingSocketClient(
                    socketUrl = wssUrl,
                    emitScope = firstVmScope,
                    deliveredEvent = scenario.nostrEventC,
                    targetSubIds = setOf(reqId),
                    onOpened = onSocketConnectionOpened,
                )
            }
            val delegateRepo = DatabaseNostrRepository(scenario.dbC, firstRepoScope, activeIdentity)
            val wrappingRepo = object : NostrRepository by delegateRepo {
                override suspend fun synchronizeNostrEventRequestProcessed(synchronizeNostrEventRequest: SynchronizeNostrEventRequest) {
                    delegateRepo.synchronizeNostrEventRequestProcessed(synchronizeNostrEventRequest)
                    if (synchronizeNostrEventRequest.id == reqId && !cancelledRightAfterClaim.isCompleted) {
                        cancelledRightAfterClaim.complete(Unit)
                        firstVmJob.cancel()
                    }
                }
            }
            SynchronizationEngine(
                activeIdentityStateFlow = activeIdentity,
                nostrRepository = wrappingRepo,
                chatRepository = DatabaseChatRepository(scenario.dbC, firstRepoScope, activeIdentity),
                relayRepository = relayRepository,
                scope = firstVmScope,
                nostrSocketClientFactory = socketFactory,
                deviceGroupRetryDelay = { 5.milliseconds },
            )

            scenario.dbC.synchronizeNostrEventRequestDao().insert(
                listOf(
                    SynchronizeNostrEventRequest(
                        id = reqId,
                        purpose = "deviceGroupTest",
                        relayURL = scenario.relay.url,
                        level = 0,
                        synchronizationFilters = arrayOf(SynchronizationFilter(ids = arrayOf(scenario.nostrEventC.id))),
                        ownerPublicKey = scenario.owner,
                    ),
                ),
            )

            withTimeout(10_000) {
                cancelledRightAfterClaim.await()
            }
            firstVmJob.join()
            // Even when cancelled right after claim returns, NonCancellable/ATOMIC cleanup resets sent -> pending.
            withTimeout(5_000) {
                while (scenario.dbC.synchronizeNostrEventRequestDao().getById(reqId)?.status != "pending") {
                    delay(10)
                }
            }
            assertEquals("pending", scenario.dbC.synchronizeNostrEventRequestDao().getById(reqId)?.status)
            assertFalse(scenario.routerC.state.value.isLinked)

            // Restart cleanly: the reset row is picked up and completes linking.
            startSyncViewModel(
                scenario = scenario,
                name = "device-c-claim-resume",
                initialReqId = reqId,
                targetVmScope = secondVmScope,
                targetRepoScope = secondRepoScope,
            )
            withTimeout(15_000) {
                while (true) {
                    val status = scenario.dbC.synchronizeNostrEventRequestDao().getById(reqId)?.status
                    if (scenario.routerC.state.value.isLinked && status == "processed") break
                    delay(15)
                }
            }
        } finally {
            firstVmScope.cancel()
            firstRepoScope.cancel()
            secondVmScope.cancel()
            secondRepoScope.cancel()
        }
    }

    @Test
    fun `multiEventResponseWithOneFailedDeferralOrEventsExceptionDoesNotAcknowledgeSharedRequest`() = runBlocking {
        // Part A: DEFER_RETRY failure alongside a NOT_HIDDEN event in the same EventsMessage must reset request to pending.
        val scenarioA = setupPendingLinkScenario("wss://dg-multi-defer.invalid")
        val harmlessNote = NostrEvent(
            id = "e".repeat(64),
            pubKey = scenarioA.owner,
            kind = 1,
            tags = emptyArray(),
            content = "ordinary note in same batch",
            sig = "0".repeat(128),
            createdAt = Instant.fromEpochSeconds(TimeUtils.now()),
        )
        val reqIdA = "multi-event-defer-then-note"
        val scopeAVmJob = SupervisorJob()
        val scopeAVm = CoroutineScope(scopeAVmJob + Dispatchers.IO)
        val scopeARepoJob = SupervisorJob()
        val scopeARepo = CoroutineScope(scopeARepoJob + Dispatchers.IO)
        try {
            val deliveryAttempt = AtomicInteger(0)
            val (repoA, _) = startSyncViewModel(
                scenario = scenarioA,
                name = "device-c-multi-a",
                initialReqId = reqIdA,
                inMemoryRetryDelay = { 60_000.milliseconds },
                targetVmScope = scopeAVm,
                targetRepoScope = scopeARepo,
                onTargetReq = { subId, emit ->
                    if (deliveryAttempt.incrementAndGet() == 1) {
                        emit(NostrIncomingMessage.EventsMessage(subId, listOf(scenarioA.nostrEventC, harmlessNote)))
                        emit(NostrIncomingMessage.EoseMessage(subId))
                    } else {
                        emit(NostrIncomingMessage.EoseMessage(subId))
                    }
                },
            )
            scenarioA.storesC.beforeTrustSaveHookForTest = { error("trust outage during batch") }
            scenarioA.storesC.beforeInboundWelcomeSaveHookForTest = { error("retention outage during batch") }
            repoA.beforeDeferredSyncInsertHookForTest = { error("insert outage during batch") }

            scenarioA.dbC.synchronizeNostrEventRequestDao().insert(
                listOf(
                    SynchronizeNostrEventRequest(
                        id = reqIdA,
                        purpose = "deviceGroupTest",
                        relayURL = scenarioA.relay.url,
                        level = 0,
                        synchronizationFilters = arrayOf(SynchronizationFilter(ids = arrayOf(scenarioA.nostrEventC.id))),
                        ownerPublicKey = scenarioA.owner,
                    ),
                ),
            )

            withTimeout(10_000) {
                while (deliveryAttempt.get() < 2) {
                    delay(20)
                }
            }
            // Wait until the unpersisted deferral settles into pending (NEVER "processed" or "complete").
            delay(150)
            val rowAfterOutage = scenarioA.dbC.synchronizeNostrEventRequestDao().getById(reqIdA)
            assertTrue(rowAfterOutage?.status == "pending" || rowAfterOutage?.status == "sent")
            assertFalse(scenarioA.routerC.state.value.isLinked)
        } finally {
            scopeAVm.cancel()
            scopeARepo.cancel()
        }

        // Part B: Inline EventsMessage routing exception fails handler settlement, resets sent -> pending, and retries cleanly.
        val scenarioB = setupPendingLinkScenario("wss://dg-events-exception.invalid")
        val reqIdB = "events-message-exception-retry"
        val scopeBVm = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scopeBRepo = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val batchAttempt = AtomicInteger(0)
            val (repoB, clientsB) = startSyncViewModel(
                scenario = scenarioB,
                name = "device-c-multi-b",
                initialReqId = reqIdB,
                targetVmScope = scopeBVm,
                targetRepoScope = scopeBRepo,
                onTargetReq = { subId, emit ->
                    batchAttempt.incrementAndGet()
                    emit(NostrIncomingMessage.EventsMessage(subId, listOf(harmlessNote, scenarioB.nostrEventC)))
                    emit(NostrIncomingMessage.EoseMessage(subId))
                },
            )
            var failFirstWelcomeRoute = true
            repoB.onBeforeRouteDeviceGroupEventForTest = { event ->
                if (event.id == scenarioB.nostrEventC.id && failFirstWelcomeRoute) {
                    failFirstWelcomeRoute = false
                    error("transient exception inside EventsMessage batch")
                }
            }

            scenarioB.dbC.synchronizeNostrEventRequestDao().insert(
                listOf(
                    SynchronizeNostrEventRequest(
                        id = reqIdB,
                        purpose = "deviceGroupTest",
                        relayURL = scenarioB.relay.url,
                        level = 0,
                        synchronizationFilters = arrayOf(SynchronizationFilter(ids = arrayOf(scenarioB.nostrEventC.id))),
                        ownerPublicKey = scenarioB.owner,
                    ),
                ),
            )

            withTimeout(15_000) {
                while (true) {
                    val status = scenarioB.dbC.synchronizeNostrEventRequestDao().getById(reqIdB)?.status
                    if (scenarioB.routerC.state.value.isLinked && status == "processed") break
                    delay(15)
                }
            }
            assertTrue(batchAttempt.get() >= 2)
            assertTrue(assertNotNull(clientsB[scenarioB.relay.url]).requestedSubIds.count { it == reqIdB } >= 2)
        } finally {
            scopeBVm.cancel()
            scopeBRepo.cancel()
        }
    }

    @Test
    fun `emptyEoseDualDaoFailureRetainsInMemoryResetRetryUntilWritable`() = runBlocking {
        val scenario = setupPendingLinkScenario("wss://dg-empty-eose-dual-fail.invalid")
        val retry1Id = "dg-retry:1:${scenario.nostrEventC.id}:112233445566"
        val firstEmptyHitResetHook = CompletableDeferred<Unit>()
        val emptyEoseCount = AtomicInteger(0)
        val (repo, _) = startSyncViewModel(
            scenario = scenario,
            name = "device-c-empty-dual-fail",
            initialReqId = "unused-initial",
            retryDelay = { 15.milliseconds },
            inMemoryRetryDelay = { 80.milliseconds },
            onTargetReq = { subId, emit ->
                if (emptyEoseCount.incrementAndGet() == 1) {
                    emit(NostrIncomingMessage.EoseMessage(subId))
                } else {
                    emit(NostrIncomingMessage.EventMessage(subId, scenario.nostrEventC))
                    emit(NostrIncomingMessage.EoseMessage(subId))
                }
            },
        )
        repo.beforeDeferredSyncInsertHookForTest = {
            error("sqlite full on dg-retry insert")
        }
        repo.beforeDeferredSyncResetHookForTest = {
            firstEmptyHitResetHook.complete(Unit)
            error("sqlite full on fallback resetSentToPending")
        }

        scenario.dbC.synchronizeNostrEventRequestDao().insert(
            listOf(
                SynchronizeNostrEventRequest(
                    id = retry1Id,
                    purpose = "deviceGroupTest",
                    relayURL = scenario.relay.url,
                    level = 0,
                    synchronizationFilters = arrayOf(SynchronizationFilter(ids = arrayOf(scenario.nostrEventC.id))),
                    ownerPublicKey = scenario.owner,
                ),
            ),
        )

        withTimeout(10_000) {
            firstEmptyHitResetHook.await()
        }
        delay(120)
        val stuckRows = scenario.dbC.synchronizeNostrEventRequestDao().getAll()
        assertEquals("sent", stuckRows.single { it.id == retry1Id }.status)
        assertEquals(1, stuckRows.count { it.id.startsWith("dg-retry:") })
        assertFalse(scenario.routerC.state.value.isLinked)

        // Without restarting the process/VM, clear storage errors; flusher resets sent -> pending and VM completes linking.
        repo.beforeDeferredSyncInsertHookForTest = null
        repo.beforeDeferredSyncResetHookForTest = null

        withTimeout(15_000) {
            while (true) {
                val status = scenario.dbC.synchronizeNostrEventRequestDao().getById(retry1Id)?.status
                if (scenario.routerC.state.value.isLinked && status == "processed") break
                delay(20)
            }
        }
    }

    @Test
    fun `storePersistenceFailureInBatchOrSingleEventResetsRequestAndRetries`(): Unit = runBlocking {
        val scenario = setupPendingLinkScenario("wss://dg-store-failure.invalid")
        val nowSec = TimeUtils.now()
        val note1 = NostrEvent(
            id = "a".repeat(64),
            pubKey = scenario.owner,
            kind = 1,
            tags = emptyArray(),
            content = "note 1",
            sig = "0".repeat(128),
            createdAt = Instant.fromEpochSeconds(nowSec),
        )
        val note2 = NostrEvent(
            id = "b".repeat(64),
            pubKey = scenario.owner,
            kind = 1,
            tags = emptyArray(),
            content = "note 2",
            sig = "0".repeat(128),
            createdAt = Instant.fromEpochSeconds(nowSec + 1),
        )
        val note3 = NostrEvent(
            id = "c".repeat(64),
            pubKey = scenario.owner,
            kind = 1,
            tags = emptyArray(),
            content = "note 3",
            sig = "0".repeat(128),
            createdAt = Instant.fromEpochSeconds(nowSec + 2),
        )

        val batchReqId = "batch-store-failure-req"
        val singleReqId = "single-store-failure-req"
        val batchAttempts = AtomicInteger(0)
        val singleAttempts = AtomicInteger(0)
        val failNote2Once = AtomicInteger(1)
        val failNote3Once = AtomicInteger(1)
        val batchFirstFailed = CompletableDeferred<Unit>()
        val singleFirstFailed = CompletableDeferred<Unit>()
        val allowBatchRetry = CompletableDeferred<Unit>()
        val allowSingleRetry = CompletableDeferred<Unit>()

        val scopeVm = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scopeRepo = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val (repo, _) = startSyncViewModel(
                scenario = scenario,
                name = "device-c-store-fail",
                initialReqId = batchReqId,
                targetVmScope = scopeVm,
                targetRepoScope = scopeRepo,
                onTargetReq = { subId, emit ->
                    when (subId) {
                        batchReqId -> {
                            val attempt = batchAttempts.incrementAndGet()
                            if (attempt == 2) allowBatchRetry.await()
                            emit(NostrIncomingMessage.EventsMessage(subId, listOf(note1, note2)))
                            emit(NostrIncomingMessage.EoseMessage(subId))
                        }
                        else -> {
                            val attempt = singleAttempts.incrementAndGet()
                            if (attempt == 2) allowSingleRetry.await()
                            emit(NostrIncomingMessage.EventMessage(subId, note3))
                            emit(NostrIncomingMessage.EoseMessage(subId))
                        }
                    }
                },
            )
            // Also match singleReqId in socket client by registering via live request below after batch passes.
            repo.beforeStoreNostrEventHookForTest = { event ->
                when (event.id) {
                    note2.id -> if (failNote2Once.getAndDecrement() > 0) {
                        batchFirstFailed.complete(Unit)
                        error("transient store failure for note2")
                    }
                    note3.id -> if (failNote3Once.getAndDecrement() > 0) {
                        singleFirstFailed.complete(Unit)
                        error("transient store failure for note3")
                    }
                }
            }

            scenario.dbC.synchronizeNostrEventRequestDao().insert(
                listOf(
                    SynchronizeNostrEventRequest(
                        id = batchReqId,
                        purpose = "deviceGroupTest",
                        relayURL = scenario.relay.url,
                        level = 0,
                        synchronizationFilters = arrayOf(SynchronizationFilter(ids = arrayOf(note1.id, note2.id))),
                        ownerPublicKey = scenario.owner,
                    ),
                ),
            )

            withTimeout(10_000) {
                batchFirstFailed.await()
            }
            // Before attempt 2 completes, the failed batch must have reset to pending/sent (never processed/complete).
            withTimeout(5_000) {
                while (batchAttempts.get() < 2) delay(10)
            }
            val batchStatusBeforeRetry = scenario.dbC.synchronizeNostrEventRequestDao().getById(batchReqId)?.status
            assertTrue(batchStatusBeforeRetry == "pending" || batchStatusBeforeRetry == "sent")
            assertEquals(null, scenario.dbC.nostrEventDao().getNostrEventById(note2.id))

            allowBatchRetry.complete(Unit)
            withTimeout(10_000) {
                while (scenario.dbC.synchronizeNostrEventRequestDao().getById(batchReqId)?.status != "processed") {
                    delay(15)
                }
            }
            assertNotNull(scenario.dbC.nostrEventDao().getNostrEventById(note1.id))
            assertNotNull(scenario.dbC.nostrEventDao().getNostrEventById(note2.id))

            // Single-event EventMessage persistence failure resets sent -> pending and retries cleanly on a dg-retry row.
            val singleRetryId = "dg-retry:1:${note3.id}:aabbccddeeff"
            scenario.dbC.synchronizeNostrEventRequestDao().insert(
                listOf(
                    SynchronizeNostrEventRequest(
                        id = singleRetryId,
                        purpose = "deviceGroupTest",
                        relayURL = scenario.relay.url,
                        level = 0,
                        synchronizationFilters = arrayOf(SynchronizationFilter(ids = arrayOf(note3.id))),
                        ownerPublicKey = scenario.owner,
                    ),
                ),
            )
            withTimeout(10_000) {
                singleFirstFailed.await()
            }
            withTimeout(5_000) {
                while (singleAttempts.get() < 2) delay(10)
            }
            val singleStatusBeforeRetry = scenario.dbC.synchronizeNostrEventRequestDao().getById(singleRetryId)?.status
            assertTrue(singleStatusBeforeRetry == "pending" || singleStatusBeforeRetry == "sent")
            assertEquals(null, scenario.dbC.nostrEventDao().getNostrEventById(note3.id))

            allowSingleRetry.complete(Unit)
            withTimeout(10_000) {
                while (scenario.dbC.synchronizeNostrEventRequestDao().getById(singleRetryId)?.status != "processed") {
                    delay(15)
                }
            }
            assertNotNull(scenario.dbC.nostrEventDao().getNostrEventById(note3.id))
            Unit
        } finally {
            scopeVm.cancel()
            scopeRepo.cancel()
        }
    }

    @Test
    fun `terminalCompletionWriteFailureResetsAndRecoversRequest`() = runBlocking {
        val scenario = setupPendingLinkScenario("wss://dg-terminal-write-fail.invalid")
        val reqId = "terminal-write-fail-req"
        val completionHookHit = CompletableDeferred<Unit>()
        val resetHookHit = CompletableDeferred<Unit>()
        val (repo, clientsByUrl) = startSyncViewModel(
            scenario = scenario,
            name = "device-c-terminal-fail",
            initialReqId = reqId,
            inMemoryRetryDelay = { 80.milliseconds },
        )

        var failCompletionOnce = true
        var failResetOnce = true
        repo.beforeSyncCompletionWriteHookForTest = { id ->
            if (id == reqId && failCompletionOnce) {
                failCompletionOnce = false
                completionHookHit.complete(Unit)
                error("sqlite busy on markProcessedIfUnsettled")
            }
        }
        repo.beforeDeferredSyncResetHookForTest = {
            if (failResetOnce) {
                failResetOnce = false
                resetHookHit.complete(Unit)
                error("sqlite busy on fallback resetSentToPending")
            }
        }

        scenario.dbC.synchronizeNostrEventRequestDao().insert(
            listOf(
                SynchronizeNostrEventRequest(
                    id = reqId,
                    purpose = "deviceGroupTest",
                    relayURL = scenario.relay.url,
                    level = 0,
                    synchronizationFilters = arrayOf(SynchronizationFilter(ids = arrayOf(scenario.nostrEventC.id))),
                    ownerPublicKey = scenario.owner,
                ),
            ),
        )

        withTimeout(10_000) {
            completionHookHit.await()
            resetHookHit.await()
        }
        // While both completion and initial reset fail, the in-memory reset flusher keeps retrying until writable.
        withTimeout(15_000) {
            while (true) {
                val status = scenario.dbC.synchronizeNostrEventRequestDao().getById(reqId)?.status
                if (scenario.routerC.state.value.isLinked &&
                    status == "processed" &&
                    assertNotNull(clientsByUrl[scenario.relay.url]).requestedSubIds.count { it == reqId } >= 2
                ) {
                    break
                }
                delay(20)
            }
        }
    }

    @Test
    fun `duplicateDeliveryUnderTwoRequestsSettlesBothWithoutOrphaningFirst`() = runBlocking {
        val scenario = setupPendingLinkScenario("wss://dg-two-req-dup.invalid")
        val dupRepoJob = SupervisorJob()
        val dupRepoScope = CoroutineScope(dupRepoJob + Dispatchers.IO)
        try {
            val repo = DatabaseNostrRepository(scenario.dbC, dupRepoScope).apply {
                deferredInMemoryRetryDelayForTest = { 120.milliseconds }
            }
            val req1 = SynchronizeNostrEventRequest(
                id = "dup-source-req-1",
                purpose = "deviceGroupTest",
                status = "sent",
                relayURL = scenario.relay.url,
                level = 0,
                synchronizationFilters = arrayOf(SynchronizationFilter(ids = arrayOf(scenario.nostrEventC.id))),
                ownerPublicKey = scenario.owner,
            )
            val req2 = req1.copy(id = "dup-source-req-2")
            scenario.dbC.synchronizeNostrEventRequestDao().insert(listOf(req1, req2))

            scenario.storesC.beforeTrustSaveHookForTest = { error("transient trust failure") }
            scenario.storesC.beforeInboundWelcomeSaveHookForTest = { error("transient retention failure") }
            repo.beforeDeferredSyncInsertHookForTest = { error("sqlite full on dg-retry insert") }

            // Defer the SAME event twice under req1 then req2 while DB insert fails.
            repo.saveNostrEvent(
                nostrEvent = scenario.nostrEventC,
                synchronizeNostrEventRequest = req1,
                synchronizationRelayURLs = listOf(scenario.relay.url),
                activeKeyPair = scenario.account,
            )
            repo.saveNostrEvent(
                nostrEvent = scenario.nostrEventC,
                synchronizeNostrEventRequest = req2,
                synchronizationRelayURLs = listOf(scenario.relay.url),
                activeKeyPair = scenario.account,
            )

            // Clear failures so the flusher consumes nostrEventC and settles BOTH req1 and req2.
            scenario.storesC.beforeTrustSaveHookForTest = null
            scenario.storesC.beforeInboundWelcomeSaveHookForTest = null
            repo.beforeDeferredSyncInsertHookForTest = null

            withTimeout(15_000) {
                while (true) {
                    val r1 = scenario.dbC.synchronizeNostrEventRequestDao().getById(req1.id)?.status
                    val r2 = scenario.dbC.synchronizeNostrEventRequestDao().getById(req2.id)?.status
                    if (scenario.routerC.state.value.isLinked && r1 == "processed" && r2 == "processed") break
                    delay(20)
                }
            }

            // Re-running completion on either request must keep both processed (no orphaned reset-to-pending).
            repo.synchronizeNostrEventRequestCompleted(req1)
            repo.synchronizeNostrEventRequestCompleted(req2)
            assertEquals("processed", scenario.dbC.synchronizeNostrEventRequestDao().getById(req1.id)?.status)
            assertEquals("processed", scenario.dbC.synchronizeNostrEventRequestDao().getById(req2.id)?.status)
        } finally {
            dupRepoScope.cancel()
        }
    }
}
