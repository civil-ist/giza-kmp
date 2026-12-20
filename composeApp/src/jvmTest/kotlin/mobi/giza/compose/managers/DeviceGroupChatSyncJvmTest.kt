package mobi.giza.compose.managers

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room3.Room
import androidx.room3.useWriterConnection
import com.vitorpamplona.marmot.GroupEventResult
import com.vitorpamplona.marmot.appComponents.AccountDevicesV1
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.client.MarmotManager
import com.vitorpamplona.marmot.client.MarmotPublisher
import com.vitorpamplona.marmot.features.accountSync.InvitationGeneration
import com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupTrust
import com.vitorpamplona.marmot.mip03GroupMessages.GroupEventEncryption
import com.vitorpamplona.mls.codec.TlsWriter
import com.vitorpamplona.mls.tree.Credential
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.crypto.frost.Frost
import fr.acinq.phoenix.security.JvmKeyStore
import fr.acinq.phoenix.utils.preferences.InternalPrefs
import fr.acinq.phoenix.utils.preferences.UserPrefs
import java.io.File
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import mobi.giza.compose.database.GENESIS_AT
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.dao.currentProfileKeyPackageEventFor
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.Confederation
import mobi.giza.compose.database.model.DkgParticipantMessage
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.GroupKeyState
import mobi.giza.compose.database.model.MarmotDeviceGroupBlob
import mobi.giza.compose.database.model.MarmotGroupEvent
import mobi.giza.compose.database.model.MarmotKeyPackage
import mobi.giza.compose.database.model.MarmotRouting
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.Relay
import mobi.giza.compose.database.model.SynchronizeNostrEventRequest
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.model.types.SynchronizationFilter
import mobi.giza.compose.database.repository.DatabaseChatRepository
import mobi.giza.compose.database.repository.DatabaseMarmotRepository
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.IdentityKind
import mobi.giza.compose.identity.toWalletId
import mobi.giza.compose.network.sockets.NostrIncomingMessage
import mobi.giza.compose.network.sockets.NostrSocketClient
import mobi.giza.compose.network.sockets.NostrSocketClientFactory
import mobi.giza.compose.network.sockets.SocketConnectionClosedCallback
import mobi.giza.compose.network.sockets.SocketConnectionOpenedCallback
import mobi.giza.compose.network.sockets.SocketConnectionReopenedCallback
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.notifications.NotificationClassifier
import mobi.giza.compose.repository.RelayRepository
import mobi.giza.compose.security.DatabaseSecretKeySource
import mobi.giza.compose.ui.view.model.SynchronizationViewModel
import mobi.giza.compose.ui.view.state.AccountDevicesStatus
import okio.Path.Companion.toPath
import org.junit.Rule
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalEncodingApi::class)
class DeviceGroupChatSyncJvmTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val openDatabases = mutableListOf<GizaDatabase>()

    @AfterTest
    fun tearDown() {
        openDatabases.forEach { runCatching { it.close() } }
        openDatabases.clear()
        JvmKeyStore.lock()
    }

    private inner class DeviceNode(
        val keys: KeyPair,
        var now: Long = TimeUtils.now(),
        val dbDir: File? = null,
        val maxCriticalOutboxShards: Int = DeviceGroupStores.MAX_CRITICAL_OUTBOX_SHARDS,
    ) {
        var db: GizaDatabase = openDb()
            private set
        val owner: HexKey = keys.pubKey.toHexKey()
        val acked = mutableListOf<Event>()
        val attempted = mutableListOf<Event>()
        val publishedWithRelays = mutableListOf<Pair<Event, Set<NormalizedRelayUrl>>>()
        var allowAck: Boolean = true

        lateinit var stores: DeviceGroupStores
            private set
        lateinit var engine: MarmotEngine
            private set
        lateinit var manager: MarmotManager
            private set
        lateinit var router: DeviceGroupRouter
            private set
        lateinit var chatRepository: DatabaseChatRepository
            private set
        lateinit var marmotRepository: DatabaseMarmotRepository
            private set
        lateinit var nostrRepository: DatabaseNostrRepository
            private set

        init {
            wire(db)
        }

        private fun openDb(): GizaDatabase {
            return if (dbDir != null) {
                val dbFile = File(dbDir, "aux.db")
                val builder = Room.databaseBuilder<GizaDatabase>(name = dbFile.absolutePath)
                getRoomDatabase(
                    builder = builder,
                    secretKeySource = DatabaseSecretKeySource.PlatformKeyStore(dbDir.absolutePath.toPath()),
                )
            } else {
                getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
            }.also { openDatabases += it }
        }

        private fun wire(database: GizaDatabase) {
            var activeCheck: () -> Boolean = { true }
            val createdStores = DeviceGroupStores(database, owner) { activeCheck() }.also {
                it.maxCriticalOutboxShards = maxCriticalOutboxShards
            }
            stores = createdStores
            database.prepareMarmotEngineForIdentity(
                deviceGroupOwner = owner,
                identityToken = createdStores,
                factory = { dbInstance ->
                    var selfEngine: MarmotEngine? = null
                    activeCheck = { selfEngine?.isActive ?: true }
                    MarmotEngine(
                        database = dbInstance,
                        deviceStores = createdStores,
                        managerFactory = { store, obligations ->
                            MarmotManager(
                                signer = NostrSignerInternal(keys),
                                store = store,
                                messageStore = null,
                                keyPackageStore = createdStores.keyPackageRotation,
                                publisher = MarmotPublisher { event, relays ->
                                    attempted += event
                                    if (!allowAck) {
                                        false
                                    } else {
                                        acked += event
                                        publishedWithRelays += event to relays
                                        true
                                    }
                                },
                                publishObligationStore = obligations,
                                deviceGroupConfig = createdStores.config(listOf("wss://relay.invalid")),
                            ).also { manager = it }
                        },
                    ).also { selfEngine = it }
                },
            )
            engine = database.marmotEngine
            router = checkNotNull(engine.deviceGroupRouter).also {
                it.clockForTest = { now }
            }
            chatRepository = DatabaseChatRepository(database, CoroutineScope(Dispatchers.Default))
            marmotRepository = DatabaseMarmotRepository(database, CoroutineScope(Dispatchers.Default))
            nostrRepository = DatabaseNostrRepository(database, CoroutineScope(Dispatchers.Default))
        }

        suspend fun boot() {
            seedOwnerProfile(this)
            engine.ensureRestored()
            router.refresh()
        }

        suspend fun coldRestart() {
            engine.awaitDrained()
            openDatabases.remove(db)
            db.close()
            db = openDb()
            wire(db)
            engine.ensureRestored()
            router.refresh()
        }

        suspend fun rewireWithoutRestore() {
            engine.awaitDrained()
            openDatabases.remove(db)
            db.close()
            db = openDb()
            wire(db)
        }
    }

    private suspend fun seedOwnerProfile(node: DeviceNode, name: String = "Account") {
        val evId = node.owner.take(32).padEnd(64, 'a')
        node.db.nostrEventDao().upsert(
            NostrEvent(
                id = evId,
                pubKey = node.owner,
                kind = 0,
                tags = emptyArray(),
                content = "{}",
                sig = "0".repeat(128),
            ),
        )
        node.db.profileDao().upsert(Profile(publicKey = node.owner, userName = name, nostrEventId = evId))
    }

    private suspend fun seedPeerProfileAndKeyPackage(
        node: DeviceNode,
        peerHex: HexKey,
        pair: Pair<KeyPackageEvent, com.vitorpamplona.mls.messages.KeyPackageBundle>,
    ): MarmotKeyPackage {
        val (event, bundle) = pair
        val profileEvId = peerHex.take(32).padEnd(64, 'b')
        node.db.nostrEventDao().upsert(
            NostrEvent(
                id = profileEvId,
                pubKey = peerHex,
                kind = 0,
                tags = emptyArray(),
                content = "{}",
                sig = "0".repeat(128),
            ),
        )
        node.db.profileDao().upsert(Profile(publicKey = peerHex, userName = "Peer", nostrEventId = profileEvId))
        node.db.nostrEventDao().upsert(
            NostrEvent(
                id = event.id,
                pubKey = event.pubKey,
                kind = event.kind,
                tags = event.tags,
                content = event.content,
                sig = event.sig,
                createdAt = Instant.fromEpochSeconds(event.createdAt),
            ),
        )
        val kp = MarmotKeyPackage(
            id = event.id,
            publicKey = peerHex,
            tlsEncodedMarmotKeyPackage = bundle.keyPackage.toTlsBytes(),
        )
        node.db.marmotKeyPackageDao().upsert(kp)
        return kp
    }

    private suspend fun recordLinkKeyPackage(target: DeviceNode, event: KeyPackageEvent) {
        target.db.nostrEventDao().upsert(
            NostrEvent(
                id = event.id,
                pubKey = event.pubKey,
                kind = event.kind,
                tags = event.tags,
                content = event.content,
                sig = event.sig,
                createdAt = Instant.fromEpochSeconds(event.createdAt),
            ),
        )
        target.db.marmotKeyPackageDao().upsert(
            MarmotKeyPackage(
                id = event.id,
                publicKey = target.owner,
                tlsEncodedMarmotKeyPackage = Base64.decode(event.content),
            ),
        )
    }

    private suspend fun pairAndLink(a: DeviceNode, b: DeviceNode): HexKey {
        val aAckStart = a.acked.size
        val bAckStart = b.acked.size
        val sessionId = b.router.startPairing()
        val kpEvent = b.acked.drop(bAckStart).filterIsInstance<KeyPackageEvent>().last()
        recordLinkKeyPackage(a, kpEvent)
        val requestWrap = b.acked.last { it is GiftWrapEvent } as GiftWrapEvent

        assertTrue(a.router.onGiftWrap(requestWrap))
        assertTrue(a.router.answerPairing(sessionId))
        val answerWrap = a.acked.drop(aAckStart).last { it is GiftWrapEvent } as GiftWrapEvent

        assertTrue(b.router.onGiftWrap(answerWrap))
        val revealWrap = b.acked.last { it is GiftWrapEvent } as GiftWrapEvent
        assertTrue(a.router.onGiftWrap(revealWrap))

        assertTrue(a.router.confirmExistingDevice(sessionId))
        val confirmExisting = a.acked.last { it is GiftWrapEvent } as GiftWrapEvent
        assertTrue(b.router.onGiftWrap(confirmExisting))

        assertTrue(b.router.confirmNewDevice())
        val confirmNew = b.acked.last { it is GiftWrapEvent } as GiftWrapEvent
        assertTrue(a.router.onGiftWrap(confirmNew))

        val welcomeWrap = a.acked.last { it is GiftWrapEvent } as GiftWrapEvent
        assertTrue(b.router.onGiftWrap(welcomeWrap))
        assertFalse(b.manager.deviceGroups!!.firstCommitDue())
        val firstCommit = b.acked.last { it is GroupEvent } as GroupEvent
        assertTrue(a.router.onGroupEvent(firstCommit))
        val latestApproval = a.manager.deviceGroups!!.trust().approvals.last()
        assertEquals(DeviceGroupTrust.Outcome.MADE, latestApproval.outcome)
        return latestApproval.slot
    }

    private suspend fun exchangeDeviceTraffic(from: DeviceNode, to: DeviceNode, fromAckOffset: Int): Int {
        val newEvents = from.acked.drop(fromAckOffset)
        for (ev in newEvents) {
            when (ev) {
                is GroupEvent -> {
                    val gid = ev.tags.firstOrNull { it.firstOrNull() == "h" }?.getOrNull(1)
                    if (gid == to.manager.deviceGroups!!.deviceGroupNostrId()) {
                        to.router.onGroupEvent(ev)
                    } else if (gid != null) {
                        to.manager.processGroupEvent(ev)
                    }
                }
                is GiftWrapEvent -> {
                    to.router.onGiftWrap(ev)
                }
            }
        }
        return from.acked.size
    }

    @Test
    fun privateKeyPackageStockTopsUpAndNeverFallsBackToPublicKeyPackages() = runBlocking<Unit> {
        val account = KeyPair()
        val a = DeviceNode(account)
        val b = DeviceNode(account)
        a.boot()
        b.boot()

        // Plant a decoy public kind:30443 KeyPackage for the same account; sync must never consume it.
        val decoyPublicKpPair = currentProfileKeyPackageEventFor(account)
        seedPeerProfileAndKeyPackage(a, a.owner, decoyPublicKpPair)

        val bSlot = pairAndLink(a, b)
        val initialHeld = a.manager.deviceGroups!!.heldFrom(bSlot, a.now)

        // Create an ordinary 0x800d room on A before B has sent private KP stock.
        val carol = KeyPair()
        val carolKp = seedPeerProfileAndKeyPackage(a, carol.pubKey.toHexKey(), currentProfileKeyPackageEventFor(carol))
        val bAckBefore = b.acked.size

        val roomId = a.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Stock Guard Room",
            creator = account,
            peerPublicKey = carol.pubKey.toHexKey(),
            peerKeyPackage = carolKp,
        )
        val routingId = a.db.chatRoomDao().findChatRoomById(roomId)!!.routingId

        // Public kind:30443 KP must NEVER satisfy sibling Add: if heldFrom == 0, missing must include bSlot.
        if (initialHeld == 0) {
            val adds = a.manager.deviceGroups!!.addNewDeviceToChats(bSlot, a.now)
            assertTrue(adds.none { add -> add.result.event?.nostrGroupId == routingId && add.missing.isEmpty() })
            assertEquals(0, a.manager.deviceGroups!!.heldFrom(bSlot, a.now))
        }

        // B ticks to top up siblings and delivers private KPs over the device group to A.
        b.router.tick()
        exchangeDeviceTraffic(b, a, bAckBefore)
        assertTrue(a.manager.deviceGroups!!.heldFrom(bSlot, a.now) > 0)

        // Confirm decoy public KP in MarmotKeyPackage table was untouched.
        assertNotNull(a.db.marmotKeyPackageDao().getMarmotKeyPackageById(decoyPublicKpPair.first.id))
    }

    @Test
    fun foundingAddAutoEnablesAccountDevicesMaterializesSiblingRoomSurvivesRestartAndAttributesOwnMessages() =
        runBlocking<Unit> {
            val account = KeyPair()
            val bDir = tempFolder.newFolder("b")
            JvmKeyStore.lock()
            JvmKeyStore.unlock("phase3a-test".toCharArray(), bDir)
            val a = DeviceNode(account)
            val b = DeviceNode(account, dbDir = bDir)
            a.boot()
            b.boot()

            pairAndLink(a, b)
            var bOffset = b.acked.size
            b.router.tick()
            bOffset = exchangeDeviceTraffic(b, a, bOffset)

            val carol = KeyPair()
            val carolHex = carol.pubKey.toHexKey()
            val carolKp = seedPeerProfileAndKeyPackage(a, carolHex, currentProfileKeyPackageEventFor(carol))

            val aBeforeRoom = a.acked.size
            val roomId = a.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
                name = "Auto Sync Room",
                creator = account,
                peerPublicKey = carolHex,
                peerKeyPackage = carolKp,
            )
            val aRoom = assertNotNull(a.db.chatRoomDao().findChatRoomById(roomId))
            val routingId = aRoom.routingId
            val aGroup = assertNotNull(a.engine.groupFor(routingId))
            assertTrue(AccountDevicesV1.isRequired(aGroup.view().extensions), "Founding Add with compatible KPs must require 0x800d")

            // Deliver sibling Add & Welcome GiftWrap from A to B.
            a.router.tick()
            val aOffset = exchangeDeviceTraffic(a, b, aBeforeRoom)

            val bRoom = assertNotNull(b.db.chatRoomDao().findChatRoomById(roomId))
            assertEquals("Auto Sync Room", bRoom.chatRoom.subject)
            assertEquals(routingId, bRoom.routingId)
            assertTrue(bRoom.localParticipants.any { it.participant.participantPublicKey.equals(a.owner, ignoreCase = true) })
            assertTrue(bRoom.localParticipants.any { it.participant.participantPublicKey.equals(carolHex, ignoreCase = true) })
            assertTrue(bRoom.localParticipants.single { it.participant.participantPublicKey.equals(a.owner, ignoreCase = true) }.participant.adminAt != null)

            // RoutedMlsGroupStateStore must NOT store the ordinary chat room in hidden device state/blobs.
            assertNull(b.db.marmotDeviceGroupStateDao().get(b.owner, routingId))
            assertNotNull(a.db.marmotDeviceGroupBlobDao().get(a.owner, "account_sync"))
            assertNotNull(b.db.marmotDeviceGroupBlobDao().get(b.owner, "account_sync"))
            val workMarker = com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupWork(
                owed = listOf(
                    com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupWork.OwedHistory(
                        chat = routingId,
                        slot = "d".repeat(64),
                        owedAt = 1_700_000_123L,
                    ),
                ),
            )
            b.stores.work.save(workMarker)
            assertNotNull(b.db.marmotDeviceGroupBlobDao().get(b.owner, "work"))

            // Cold restart B and confirm sync state, work store & materialized room survive.
            b.coldRestart()
            assertEquals(1_700_000_123L, b.stores.work.load()?.owed?.single()?.owedAt)
            assertNotNull(b.db.chatRoomDao().findChatRoomById(roomId))
            assertTrue(b.engine.groupFor(routingId) != null)
            assertEquals(1, a.router.state.value.chatSyncSummary.syncedChatCount)
            assertEquals(1, b.router.state.value.chatSyncSummary.syncedChatCount)
            assertTrue((b.router.state.value.chatSyncSummary.remainingExpectedChats ?: 0L) == 0L)

            // A sends an MLS chat message; B receives it as own-account (isUserMessage = true), unread = 0, no notification.
            val sentBundle = a.manager.buildTextMessage(routingId, "Hello from device A")
            val publishedGroupEvent = sentBundle.outbound.signedEvent
            b.db.nostrEventDao().upsert(
                NostrEvent(
                    id = publishedGroupEvent.id,
                    pubKey = publishedGroupEvent.pubKey,
                    kind = publishedGroupEvent.kind,
                    tags = publishedGroupEvent.tags,
                    content = publishedGroupEvent.content,
                    sig = publishedGroupEvent.sig,
                    createdAt = Instant.fromEpochSeconds(publishedGroupEvent.createdAt),
                ),
            )
            b.db.marmotGroupEventDao().upsert(
                MarmotGroupEvent(
                    id = publishedGroupEvent.id,
                    userPublicKey = b.owner,
                    publicKey = publishedGroupEvent.pubKey,
                    chatRoomId = roomId,
                    signature = publishedGroupEvent.sig,
                    encryptedContent = publishedGroupEvent.content,
                    expiresAt = null,
                    createdAt = Instant.fromEpochSeconds(publishedGroupEvent.createdAt),
                ),
            )
            val decrypted = b.manager.processGroupEvent(publishedGroupEvent) as GroupEventResult.ApplicationMessage
            val senderId = b.engine.groupFor(routingId)?.applicationSenderIdentity(decrypted)
            val chatMessage = ChatMessage.fromGroupEventResult(
                database = b.db,
                activeKeyPair = account,
                groupEvent = publishedGroupEvent,
                groupEventResult = decrypted.copy(groupId = roomId),
                senderIdentity = senderId,
            )
            assertNotNull(chatMessage)
            assertTrue(chatMessage.isUserMessage)
            b.db.chatMessageDao().upsert(chatMessage)
            assertEquals(0, b.db.notificationDao().unreadCount(roomId))
            assertNull(NotificationClassifier.categoryOf(chatMessage))
            assertTrue(aOffset > aBeforeRoom)
        }

    @Test
    fun existingPreAccountDevicesRoomShowsTruthfulSummaryAndGapFillsAfterUngovernedAndGovernedActivation() =
        runBlocking<Unit> {
            val account = KeyPair()
            val a = DeviceNode(account)
            a.boot()

            val carol = KeyPair()
            val carolHex = carol.pubKey.toHexKey()
            val carolKp = seedPeerProfileAndKeyPackage(a, carolHex, currentProfileKeyPackageEventFor(carol))

            // 1. Existing current-profile room built WITHOUT 0x800d required (simulates pre-Phase-3a room)
            val legacyStyleCurrentRoomId = "1".repeat(64)
            val created = MarmotGroupFactory.create(
                creator = account,
                roomId = legacyStyleCurrentRoomId,
                name = "Pre-Sync Room",
                description = null,
                adminPublicKeys = listOf(a.owner),
                relays = listOf("wss://relay.invalid"),
                profile = MarmotProfile.CURRENT,
                supportedComponents = CurrentProfileGroupFactory.SUPPORTED_COMPONENTS,
            )
            a.db.chatRoomDao().upsert(
                ChatRoom(
                    id = legacyStyleCurrentRoomId,
                    userPublicKey = a.owner,
                    subject = "Pre-Sync Room",
                    description = null,
                    mlsGroupState = created.group.saveState().encodeTls().toHex(),
                    joinedGroupAt = Instant.fromEpochSeconds(a.now),
                ),
            )
            a.db.marmotRoutingDao().upsert(MarmotRouting(created.routingId, legacyStyleCurrentRoomId))
            a.db.participantDao().upsert(
                listOf(
                    Participant(participantPublicKey = a.owner, chatRoomId = legacyStyleCurrentRoomId, relayHint = null),
                    Participant(participantPublicKey = carolHex, chatRoomId = legacyStyleCurrentRoomId, relayHint = null),
                ),
            )
            assertNotNull(a.engine.groupFor(created.routingId))
            val stagedInvite = a.engine.groupManager.stageAddMembers(created.routingId, listOf(carolKp.tlsEncodedMarmotKeyPackage))
            a.engine.groupManager.installState(created.routingId, stagedInvite.pendingState)

            // Also seed a legacy Marmot room so the summary reports LEGACY_PROFILE truthfully.
            val legacyRoomId = "2".repeat(64)
            a.db.chatRoomDao().upsert(
                ChatRoom(
                    id = legacyRoomId,
                    userPublicKey = a.owner,
                    subject = "Legacy Room",
                    description = null,
                    mlsGroupState = "00".repeat(32),
                    joinedGroupAt = Instant.fromEpochSeconds(a.now),
                ),
            )

            // Link device B and give A its private KeyPackage stock.
            val b = DeviceNode(account)
            b.boot()
            pairAndLink(a, b)
            var bOffset = b.acked.size
            b.router.tick()
            bOffset = exchangeDeviceTraffic(b, a, bOffset)

            a.router.refresh()
            val initialSummary = a.router.state.value.chatSyncSummary
            assertEquals(0, initialSummary.syncedChatCount)
            assertTrue(initialSummary.unsyncedChats.any { it.chatRoomId == legacyStyleCurrentRoomId && it.reason == UnsyncedChatReason.ACCOUNT_DEVICES_NOT_ENABLED })
            assertTrue(initialSummary.unsyncedChats.any { it.chatRoomId == legacyRoomId && it.reason == UnsyncedChatReason.LEGACY_PROFILE })

            val localPreRoom = assertNotNull(a.db.chatRoomDao().findChatRoomById(legacyStyleCurrentRoomId))
            assertEquals(AccountDevicesStatus.CanEnable(governed = false), a.chatRepository.accountDevicesStatus(localPreRoom))

            // Activate 0x800d on ungoverned room -> confirm pending obligation -> B gets gap-filled!
            val ackBeforeActivate = a.acked.size
            a.db.marmotOutboundDao().activateAccountDevices(localPreRoom)
            a.db.marmotPublishObligationDao().getAll().forEach { obligation ->
                val commitRow = a.db.marmotCommitResultDao().getByObligationId(obligation.obligationId)
                if (commitRow?.chatRoomId == legacyStyleCurrentRoomId) {
                    a.engine.confirmPublished(obligation.obligationId, commitRow.id)
                }
            }
            assertTrue(AccountDevicesV1.isRequired(a.engine.groupFor(created.routingId)!!.view().extensions))
            assertEquals(AccountDevicesStatus.Enabled, a.chatRepository.accountDevicesStatus(a.db.chatRoomDao().findChatRoomById(legacyStyleCurrentRoomId)!!))

            // Gap-fill discovers the newly-0x800d room and welcomes B!
            a.router.onRoomAdmitted(created.routingId, founded = false)
            a.router.tick()
            exchangeDeviceTraffic(a, b, ackBeforeActivate)
            assertNotNull(b.db.chatRoomDao().findChatRoomById(legacyStyleCurrentRoomId))
            assertEquals(1, a.router.state.value.chatSyncSummary.syncedChatCount)

            // 2. Governed room proposes 0x800d through GovernanceManager rather than staging an unapproved direct commit.
            val govAsAdminRoomId = KeyPair().pubKey.toHexKey()
            val keyedAdmin = MarmotRoomIdentity.describe(SharedKeyDerivation.describe("Admins."), govAsAdminRoomId)
            val govAsAdminGroup = MarmotGroupFactory.create(
                creator = account,
                roomId = govAsAdminRoomId,
                name = "Governed Admin",
                description = GovernanceMarker.describe(keyedAdmin, minimumAdmins = 1),
                adminPublicKeys = listOf(a.owner),
                relays = listOf("wss://relay.invalid"),
                profile = MarmotProfile.CURRENT,
                supportedComponents = CurrentProfileGroupFactory.SUPPORTED_COMPONENTS,
            )
            a.db.chatRoomDao().upsert(
                ChatRoom(
                    id = govAsAdminRoomId,
                    userPublicKey = a.owner,
                    subject = "Governed Admin",
                    description = null,
                    mlsGroupState = govAsAdminGroup.group.saveState().encodeTls().toHex(),
                    joinedGroupAt = Instant.fromEpochSeconds(a.now),
                ),
            )
            a.db.marmotRoutingDao().upsert(MarmotRouting(govAsAdminGroup.routingId, govAsAdminRoomId))
            a.db.participantDao().upsert(
                listOf(
                    Participant(
                        participantPublicKey = a.owner,
                        chatRoomId = govAsAdminRoomId,
                        relayHint = null,
                        adminAt = Instant.fromEpochSeconds(a.now),
                    ),
                ),
            )
            val ceremonyId = "c".repeat(64)
            val holders = listOf(a.owner, carolHex)
            val hosts = listOf(
                ChillDkgRitualManager.deriveHostPublicKey(checkNotNull(account.privKey)).value.toHex(),
                "02" + KeyPair().pubKey.toHexKey(),
            )
            val sortedIds = hosts.map { host -> hosts.sorted().indexOf(host) }
            val keyMaterial = Frost.trustedDealerKeygen(
                PrivateKey(ByteVector32("ab".repeat(32))),
                holders.size,
                2,
            )
            a.db.dkgSessionDao().upsert(
                DkgSession(
                    id = ceremonyId,
                    chatRoomId = govAsAdminRoomId,
                    coordinatorPublicKey = a.owner,
                    userPublicKey = a.owner,
                    threshold = 2,
                    participantCount = holders.size,
                    stage = DkgRitualStage.COMPLETE,
                    hostPublicKey = hosts[0],
                    round1Random = "1".repeat(64),
                    round2AuxRandom = "2".repeat(64),
                    thresholdPublicKey = keyMaterial.thresholdPublicKey.value.toHex(),
                    secretShare = keyMaterial.secretShares[sortedIds[0]].value.toHex(),
                    publicShares = keyMaterial.publicShares.joinToString(",") { it.value.toHex() },
                ),
            )
            holders.forEachIndexed { i, holder ->
                a.db.dkgSessionDao().upsert(
                    DkgParticipantMessage(
                        sessionId = ceremonyId,
                        participantPublicKey = holder,
                        kind = DkgRitualEvents.HOST_KEY,
                        payload = hosts[i],
                    ),
                )
            }
            a.db.groupKeyStateDao().upsert(
                GroupKeyState(
                    chatRoomId = govAsAdminRoomId,
                    dkgSessionId = ceremonyId,
                    thresholdPublicKey = keyMaterial.thresholdPublicKey.value.toHex(),
                    derivationPath = SharedKeyDerivation.formatPath(SharedKeyDerivation.MARMOT_ADMIN_GROUP_PATH),
                    announcedBy = govAsAdminRoomId,
                    announcedAt = Instant.fromEpochSeconds(a.now),
                ),
            )
            assertNotNull(a.engine.groupFor(govAsAdminGroup.routingId))

            val localGovRoom = assertNotNull(a.db.chatRoomDao().findChatRoomById(govAsAdminRoomId))
            assertEquals(AccountDevicesStatus.CanEnable(governed = true), a.chatRepository.accountDevicesStatus(localGovRoom))
            a.chatRepository.activateAccountDevices(localGovRoom)
            val proposals = a.db.governanceProposalDao().getForRoom(govAsAdminRoomId)
            assertTrue(proposals.isNotEmpty(), "Governed room must open a governance proposal instead of bypassing approval")
            assertFalse(AccountDevicesV1.isRequired(a.engine.groupFor(govAsAdminGroup.routingId)!!.view().extensions))
        }

    @Test
    fun deviceRemovalCleansOrdinaryChatLeavesAndConfederationWelcomeIsRefusedFailClosed() = runBlocking<Unit> {
        val account = KeyPair()
        val a = DeviceNode(account)
        val b = DeviceNode(account)
        a.boot()
        b.boot()

        val bSlot = pairAndLink(a, b)
        var bOffset = b.acked.size
        b.router.tick()
        bOffset = exchangeDeviceTraffic(b, a, bOffset)

        val carol = KeyPair()
        val carolKp = seedPeerProfileAndKeyPackage(a, carol.pubKey.toHexKey(), currentProfileKeyPackageEventFor(carol))

        val aBeforeRoom = a.acked.size
        val roomId = a.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Removal Cleanup Room",
            creator = account,
            peerPublicKey = carol.pubKey.toHexKey(),
            peerKeyPackage = carolKp,
        )
        val routingId = a.db.chatRoomDao().findChatRoomById(roomId)!!.routingId
        a.router.tick()
        exchangeDeviceTraffic(a, b, aBeforeRoom)

        val groupBeforeRemoval = assertNotNull(a.engine.groupFor(routingId))
        assertEquals(
            2,
            groupBeforeRemoval.members().count {
                (it.second.credential as? Credential.Basic)?.identity?.toHexKey().equals(a.owner, ignoreCase = true)
            },
        )

        // Verify device-group traffic contains zero FROST ritual kinds.
        val allSentKinds = a.acked.map { it.kind }.toSet()
        assertTrue((30320..30329).none { it in allSentKinds })

        // Remove B from device group -> B's leaf in the ordinary 0x800d chat room is removed too.
        assertTrue(a.router.removeDevice(bSlot))
        a.router.tick()
        val groupAfterRemoval = assertNotNull(a.engine.groupFor(routingId))
        assertEquals(
            1,
            groupAfterRemoval.members().count {
                (it.second.credential as? Credential.Basic)?.identity?.toHexKey().equals(a.owner, ignoreCase = true)
            },
        )

        // Confederation guard: SiblingRoomMaterializer refuses a confederation group id fail-closed.
        val confId = "9".repeat(64)
        val confGroup = MarmotGroupFactory.create(
            creator = account,
            roomId = confId,
            name = "Confederation",
            description = null,
            adminPublicKeys = listOf(a.owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        b.db.confederationCeremonyDao().upsertConfederation(
            Confederation(
                id = confId,
                publicKey = confId,
                proposalId = "0".repeat(64),
                ceremonyId = "ceremony-1",
                name = "Confederation",
                roster = "{}",
                keyState = "00",
                genesis = "00",
                configSeq = 0L,
                rosterHash = "1".repeat(64),
                keyStateHash = "2".repeat(64),
                recoveryPackages = "{}",
            ),
        )
        assertFalse(
            SiblingRoomMaterializer.materialize(
                database = b.db,
                ownerPublicKey = b.owner,
                routingId = confGroup.routingId,
                stateBytes = confGroup.group.saveState().encodeTls(),
            ),
        )
        assertNull(b.db.chatRoomDao().findChatRoomById(confId))
    }

    @Test
    fun threeDeviceRevocationStripsGoneLeafFromRoomOnSurvivingPeer() = runBlocking<Unit> {
        val account = KeyPair()
        val a = DeviceNode(account)
        val b = DeviceNode(account)
        val c = DeviceNode(account)
        a.boot()
        b.boot()
        c.boot()

        pairAndLink(a, b)
        val bOffsetAfterLink = b.acked.size
        b.router.tick()
        exchangeDeviceTraffic(b, a, bOffsetAfterLink)

        val aBeforeC = a.acked.size
        val cBeforeLink = c.acked.size
        val cSlot = pairAndLink(a, c)
        exchangeDeviceTraffic(a, b, aBeforeC)
        exchangeDeviceTraffic(c, b, cBeforeLink)
        val cOffset = c.acked.size
        c.router.tick()
        exchangeDeviceTraffic(c, a, cOffset)
        exchangeDeviceTraffic(c, b, cOffset)

        val aAfterC = a.acked.size
        a.router.tick()
        exchangeDeviceTraffic(a, b, aAfterC)
        exchangeDeviceTraffic(a, c, aAfterC)

        val bBeforeC = b.acked.size
        b.router.tick()
        exchangeDeviceTraffic(b, a, bBeforeC)
        exchangeDeviceTraffic(b, c, bBeforeC)

        val cSecond = c.acked.size
        c.router.tick()
        exchangeDeviceTraffic(c, b, cSecond)
        val bThird = b.acked.size
        b.router.tick()
        exchangeDeviceTraffic(b, c, bThird)

        val carol = KeyPair()
        val carolKp = seedPeerProfileAndKeyPackage(b, carol.pubKey.toHexKey(), currentProfileKeyPackageEventFor(carol))
        val bBeforeRoom = b.acked.size
        val roomId = b.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "B+C Only Room",
            creator = account,
            peerPublicKey = carol.pubKey.toHexKey(),
            peerKeyPackage = carolKp,
        )
        val routingId = b.db.chatRoomDao().findChatRoomById(roomId)!!.routingId
        assertNotNull(b.engine.groupFor(routingId))
        b.router.onRoomAdmitted(routingId, founded = true)
        b.router.tick()
        b.router.tick()
        exchangeDeviceTraffic(b, c, bBeforeRoom)

        assertNull(a.engine.groupFor(routingId))
        val bGroupBefore = assertNotNull(b.engine.groupFor(routingId))
        assertNotNull(c.engine.groupFor(routingId))
        assertEquals(
            2,
            bGroupBefore.members().count {
                (it.second.credential as? Credential.Basic)?.identity?.toHexKey().equals(b.owner, ignoreCase = true)
            },
        )

        val aBeforeRemove = a.acked.size
        assertTrue(a.router.removeDevice(cSlot))
        val bBeforeRevoke = b.acked.size
        exchangeDeviceTraffic(a, b, aBeforeRemove)

        val bGroupAfter = assertNotNull(b.engine.groupFor(routingId))
        assertEquals(
            1,
            bGroupAfter.members().count {
                (it.second.credential as? Credential.Basic)?.identity?.toHexKey().equals(b.owner, ignoreCase = true)
            },
        )
        assertTrue(
            b.acked.drop(bBeforeRevoke).any {
                it is GroupEvent && it.tags.any { tag -> tag.firstOrNull() == "h" && tag.getOrNull(1) == routingId }
            },
        )
    }

    @Test
    fun durableOutboxRetainsExactSignedEventAcrossRelayFailureAndColdRestart() = runBlocking<Unit> {
        val outboxDir = tempFolder.newFolder("outbox-b")
        JvmKeyStore.lock()
        JvmKeyStore.unlock("phase3a-test".toCharArray(), outboxDir)

        val account = KeyPair()
        val a = DeviceNode(account)
        val b = DeviceNode(account, dbDir = outboxDir)
        a.boot()
        b.boot()

        pairAndLink(a, b)
        b.allowAck = false
        val ackedBeforeFailure = b.acked.size
        b.router.tick()

        assertEquals(ackedBeforeFailure, b.acked.size)
        val pendingIds = b.stores.loadPendingOutboxEvents().map { it.eventId }
        assertTrue(pendingIds.isNotEmpty(), "Failed relay publishes must persist in durable device-group outbox")
        assertTrue(pendingIds.none { id -> b.acked.any { it.id == id } })

        b.coldRestart()
        assertEquals(pendingIds, b.stores.loadPendingOutboxEvents().map { it.eventId })

        b.allowAck = true
        b.router.tick()
        assertTrue(pendingIds.all { id -> b.acked.any { it.id == id } })
        assertTrue(b.stores.loadPendingOutboxEvents().isEmpty())
    }

    @Test
    fun materializedRoomSurvivesDisposableNostrEventDeletionAndSyntheticAnchorAvoidsKindZero() = runBlocking<Unit> {
        val account = KeyPair()
        val b = DeviceNode(account)
        b.engine.ensureRestored()
        b.router.refresh()

        val disposableId = "d".repeat(64)
        b.db.nostrEventDao().upsert(
            NostrEvent(
                id = disposableId,
                pubKey = account.pubKey.toHexKey(),
                kind = GiftWrapEvent.KIND,
                tags = emptyArray(),
                content = "",
                sig = "0".repeat(128),
            ),
        )

        val a = DeviceNode(account)
        a.boot()
        val carol = KeyPair()
        val carolHex = carol.pubKey.toHexKey()
        val carolKp = seedPeerProfileAndKeyPackage(a, carolHex, currentProfileKeyPackageEventFor(carol))
        val anchorRoomId = a.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Disposable Anchor Guard",
            creator = account,
            peerPublicKey = carolHex,
            peerKeyPackage = carolKp,
        )
        val anchorRoutingId = a.db.chatRoomDao().findChatRoomById(anchorRoomId)!!.routingId
        val roomStateBytes = a.engine.groupFor(anchorRoutingId)!!.saveState().encodeTls()

        // Pre-seed both owner and peer as existing GENESIS_AT placeholders anchored to the disposable wrap.
        b.db.profileDao().upsert(
            Profile(
                displayName = "LOADING...",
                publicKey = b.owner,
                createdAt = GENESIS_AT,
                nostrEventId = disposableId,
            ),
        )
        b.db.profileDao().upsert(
            Profile(
                displayName = "LOADING...",
                publicKey = carolHex,
                createdAt = GENESIS_AT,
                nostrEventId = disposableId,
            ),
        )

        assertTrue(
            SiblingRoomMaterializer.materialize(
                database = b.db,
                ownerPublicKey = b.owner,
                routingId = anchorRoutingId,
                stateBytes = roomStateBytes,
            ),
        )
        b.db.chatMessageDao().upsert(
            ChatMessage(
                senderPublicKey = carolHex,
                isUserMessage = false,
                giftWrapPayloadId = null,
                marmotGroupEventId = null,
                marmotInnerEventId = null,
                chatRoomId = anchorRoomId,
                content = "survives wrap deletion",
                createdAt = Instant.fromEpochSeconds(b.now),
            ),
        )

        b.db.useWriterConnection { conn ->
            conn.usePrepared("DELETE FROM NostrEvent WHERE id = '$disposableId'") { it.step() }
        }

        assertNull(b.db.nostrEventDao().getNostrEventById(disposableId))
        val ownerAfter = assertNotNull(b.db.profileDao().getProfileByPublicKey(b.owner))
        val carolAfter = assertNotNull(b.db.profileDao().getProfileByPublicKey(carolHex))
        assertTrue(ownerAfter.nostrEventId != disposableId)
        assertTrue(carolAfter.nostrEventId != disposableId)
        assertNull(b.db.profileDao().observeProfileWithFollowersByPublicKey(b.owner).first())
        assertNotNull(b.db.chatRoomDao().findChatRoomById(anchorRoomId))
        assertEquals(1, b.db.chatMessageDao().getChatMessagesByChatRoomId(anchorRoomId).size)
    }

    @Test
    fun failedMaterializationEvictsInMemoryGroupAndOnRoomAdmittedAdoptsUnloadedRoom() = runBlocking<Unit> {
        val account = KeyPair()
        val b = DeviceNode(account)
        b.boot()

        // An unrejected ordinary group held in memory is not scanned or evicted blindly on tick.
        val healthyRoom = MarmotGroupFactory.create(
            creator = account,
            roomId = "c".repeat(64),
            name = "Healthy In-Memory Group",
            description = null,
            adminPublicKeys = listOf(b.owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        b.manager.groupManager.adoptGroup(healthyRoom.routingId, healthyRoom.group)
        assertTrue(healthyRoom.routingId in b.manager.groupManager.activeGroupIds())

        val stuckRoomId = "e".repeat(64)
        val stuckGroup = MarmotGroupFactory.create(
            creator = account,
            roomId = stuckRoomId,
            name = "Unmaterialized",
            description = null,
            adminPublicKeys = listOf(b.owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        // Temporarily block materialization so RoutedMlsGroupStateStore.save fails after adopting into memory.
        b.db.confederationCeremonyDao().upsertConfederation(
            Confederation(
                id = stuckRoomId,
                publicKey = stuckRoomId,
                proposalId = "0".repeat(64),
                ceremonyId = "ceremony-stuck",
                name = "Confederation",
                roster = "{}",
                keyState = "00",
                genesis = "00",
                configSeq = 0L,
                rosterHash = "1".repeat(64),
                keyStateHash = "2".repeat(64),
                recoveryPackages = "{}",
            ),
        )
        val saveFailure = runCatching {
            b.manager.groupManager.adoptGroup(stuckGroup.routingId, stuckGroup.group)
        }.exceptionOrNull()
        assertNotNull(saveFailure)
        assertTrue(stuckGroup.routingId in b.manager.groupManager.activeGroupIds())
        assertNull(b.db.chatRoomDao().findChatRoomById(stuckRoomId))

        b.router.tick()
        assertFalse(stuckGroup.routingId in b.manager.groupManager.activeGroupIds())
        assertTrue(healthyRoom.routingId in b.manager.groupManager.activeGroupIds())

        // Once unblocked, re-adopting succeeds without restart or AlreadyInGroup.
        b.db.useWriterConnection { conn ->
            conn.usePrepared("DELETE FROM Confederation WHERE id = '$stuckRoomId'") { it.step() }
        }
        b.manager.groupManager.adoptGroup(stuckGroup.routingId, stuckGroup.group)
        assertTrue(stuckGroup.routingId in b.manager.groupManager.activeGroupIds())
        assertNotNull(b.db.chatRoomDao().findChatRoomById(stuckRoomId))

        val admitDir = tempFolder.newFolder("admit-a")
        JvmKeyStore.lock()
        JvmKeyStore.unlock("phase3a-test".toCharArray(), admitDir)
        val a = DeviceNode(account, dbDir = admitDir)
        val peerDevice = DeviceNode(account)
        a.boot()
        peerDevice.boot()
        pairAndLink(a, peerDevice)

        val roomId = KeyPair().pubKey.toHexKey()
        val unloadedGroup = MarmotGroupFactory.create(
            creator = account,
            roomId = roomId,
            name = "Unloaded Leave Room",
            description = null,
            adminPublicKeys = listOf(a.owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
            supportedComponents = CurrentProfileGroupFactory.SUPPORTED_COMPONENTS,
        )
        a.db.chatRoomDao().upsert(
            ChatRoom(
                id = roomId,
                userPublicKey = a.owner,
                subject = "Unloaded Leave Room",
                description = null,
                mlsGroupState = unloadedGroup.group.saveState().encodeTls().toHex(),
                joinedGroupAt = Instant.fromEpochSeconds(a.now),
            ),
        )
        val routingId = unloadedGroup.routingId
        a.db.marmotRoutingDao().upsert(MarmotRouting(routingId, roomId))
        a.db.participantDao().upsert(
            listOf(
                Participant(
                    participantPublicKey = a.owner,
                    chatRoomId = roomId,
                    relayHint = null,
                    adminAt = Instant.fromEpochSeconds(a.now),
                ),
            ),
        )

        assertNull(a.manager.groupManager.getGroup(routingId))

        a.router.onRoomAdmitted(routingId, founded = false)
        assertNotNull(a.manager.groupManager.getGroup(routingId))

        // Cold entry without calling ensureRestored() first must not self-deadlock on router mutex.
        a.rewireWithoutRestore()
        val ackBeforeColdEntry = a.acked.size
        withTimeout(5_000L) {
            a.router.onRoomAdmitted(routingId, founded = false)
            a.router.beforeRoomLeave(routingId)
        }
        assertNotNull(a.manager.groupManager.getGroup(routingId))
        assertTrue(
            a.acked.drop(ackBeforeColdEntry).any {
                it is GroupEvent && it.tags.any { tag -> tag.firstOrNull() == "h" && tag.getOrNull(1) == a.manager.deviceGroups!!.deviceGroupNostrId() }
            },
        )
    }

    @Test
    fun tickPreservesOrdinaryRoomRawTlsPublishObligationsAndOutboxBackpressureNeverEvicts() = runBlocking<Unit> {
        val account = KeyPair()
        val a = DeviceNode(account)
        val b = DeviceNode(account)
        a.boot()
        b.boot()
        pairAndLink(a, b)

        // 1. Ordinary-room raw TLS framedCommitBytes obligation must never be failed by device-group tick().
        val carol = KeyPair()
        val carolKp = seedPeerProfileAndKeyPackage(a, carol.pubKey.toHexKey(), currentProfileKeyPackageEventFor(carol))
        val roomId = a.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Ordinary Tls Obligation",
            creator = account,
            peerPublicKey = carol.pubKey.toHexKey(),
            peerKeyPackage = carolKp,
        )
        val routingId = a.db.chatRoomDao().findChatRoomById(roomId)!!.routingId
        assertNotNull(a.engine.groupFor(routingId))
        val staged = a.engine.groupManager.stageCommit(routingId)
        val tlsObligation = a.engine.gate.prepare(
            groupId = routingId,
            staged = staged,
            outboundBytes = staged.result.framedCommitBytes,
            recipientScope = listOf("wss://relay.invalid"),
        )
        a.router.tick()
        assertTrue(
            a.engine.gate.allPending().any { it.obligationId == tlsObligation.obligationId },
            "Ordinary raw TLS obligation must remain intact rather than being resolved FAILED by device-group tick()",
        )

        // 2. Outbox capacity applies backpressure without evicting older pending events.
        val signer = NostrSignerInternal(account)
        val entries = (1..DeviceGroupStores.MAX_PENDING_OUTBOX_EVENTS).map { idx ->
            val ev = signer.sign<GroupEvent>(
                createdAt = b.now + idx,
                kind = GroupEvent.KIND,
                tags = arrayOf(arrayOf("h", b.manager.deviceGroups!!.deviceGroupNostrId()!!)),
                content = "outbox-$idx",
            )
            PendingDeviceGroupEvent(ev.id, b.manager.deviceGroups!!.deviceGroupNostrId()!!, ev.toJson())
        }
        b.stores.enqueuePendingOutboxEvents(entries)
        assertEquals(DeviceGroupStores.MAX_PENDING_OUTBOX_EVENTS, b.stores.pendingOutboxCount())

        val overflowEv = signer.sign<GroupEvent>(
            createdAt = b.now + 999L,
            kind = GroupEvent.KIND,
            tags = arrayOf(arrayOf("h", b.manager.deviceGroups!!.deviceGroupNostrId()!!)),
            content = "overflow",
        )
        val overflowError = runCatching {
            b.stores.enqueuePendingOutboxEvents(
                listOf(
                    PendingDeviceGroupEvent(
                        overflowEv.id,
                        b.manager.deviceGroups!!.deviceGroupNostrId()!!,
                        overflowEv.toJson(),
                    ),
                ),
            )
        }.exceptionOrNull()
        assertNotNull(overflowError)
        assertEquals(entries.map { it.eventId }, b.stores.loadPendingOutboxEvents().map { it.eventId })
    }

    @Test
    fun siblingDeclineSelfRemoveSurvivesFullRegularOutboxAndColdRestartAndFullCriticalOutboxFailsClosed() =
        runBlocking<Unit> {
            val bDir = tempFolder.newFolder("full-outbox-decline-b")
            JvmKeyStore.lock()
            JvmKeyStore.unlock("phase3a-test".toCharArray(), bDir)

            val account = KeyPair()
            val a = DeviceNode(account)
            val b = DeviceNode(account, dbDir = bDir, maxCriticalOutboxShards = 1)
            a.boot()
            b.boot()
            pairAndLink(a, b)

            val bAfterLink = b.acked.size
            b.router.tick()
            exchangeDeviceTraffic(b, a, bAfterLink)

            val carol = KeyPair()
            val carolNode = DeviceNode(carol)
            carolNode.boot()
            val roomOnlyRelay = "wss://room-only.relay.invalid"
            val normalizedRoomOnlyRelay = assertNotNull(RelayUrlNormalizer.normalizeOrNull(roomOnlyRelay))
            val (accountKpEvent, accountKpBundle) = currentProfileKeyPackageEventFor(account)
            val accountKp = seedPeerProfileAndKeyPackage(carolNode, a.owner, accountKpEvent to accountKpBundle)
            val aBeforeRoom = a.acked.size
            val roomId = carolNode.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
                name = "Decline Under Full Regular Outbox",
                creator = carol,
                peerPublicKey = a.owner,
                peerKeyPackage = accountKp,
                relays = listOf(roomOnlyRelay),
            )
            val welcomePayload = carolNode.db.giftWrapPayloadDao().getByKinds(listOf(444)).last()
            val (_, routingId) = a.manager.groupManager.processWelcome(
                Base64.decode(welcomePayload.content),
                accountKpBundle,
            )
            assertNotNull(a.engine.groupFor(routingId))
            a.router.onRoomAdmitted(routingId, founded = false)
            a.router.tick()
            exchangeDeviceTraffic(a, b, aBeforeRoom)
            assertNotNull(b.engine.groupFor(routingId))

            val deviceGroupId = assertNotNull(b.manager.deviceGroups!!.deviceGroupNostrId())
            val signer = NostrSignerInternal(account)
            val regularEntries = (1..DeviceGroupStores.MAX_PENDING_OUTBOX_EVENTS).map { idx ->
                val ev = signer.sign<GroupEvent>(
                    createdAt = b.now + idx,
                    kind = GroupEvent.KIND,
                    tags = arrayOf(arrayOf("h", deviceGroupId)),
                    content = "regular-$idx",
                )
                PendingDeviceGroupEvent(ev.id, deviceGroupId, ev.toJson())
            }
            b.stores.enqueuePendingOutboxEvents(regularEntries)
            assertEquals(DeviceGroupStores.MAX_PENDING_OUTBOX_EVENTS, b.stores.pendingOutboxCount())

            // A leaves and emits a sibling decline while B's regular outbox is full and relays refuse ACK.
            b.allowAck = false
            val aBeforeLeave = a.acked.size
            a.router.beforeRoomLeave(routingId)
            val declineEvent = a.acked.drop(aBeforeLeave).filterIsInstance<GroupEvent>().first { ev ->
                ev.tags.any { tag -> tag.firstOrNull() == "h" && tag.getOrNull(1) == deviceGroupId }
            }
            assertTrue(b.router.onGroupEvent(declineEvent))
            assertNull(b.manager.groupManager.getGroup(routingId))

            val criticalBeforeRestart = b.stores.loadPendingCriticalOutboxEvents()
            assertTrue(
                criticalBeforeRestart.any { it.nostrGroupId.equals(routingId, ignoreCase = true) },
                "SelfRemove proposal for declined room must persist in critical outbox even when regular outbox is full",
            )
            val selfRemoveEntry = criticalBeforeRestart.first { it.nostrGroupId.equals(routingId, ignoreCase = true) }
            val selfRemoveId = selfRemoveEntry.eventId
            assertEquals(listOf(normalizedRoomOnlyRelay.url), selfRemoveEntry.targetRelays)
            assertEquals(regularEntries.map { it.eventId }, b.stores.loadPendingOutboxEvents().map { it.eventId })

            // Genuine cold restart before any ACK must preserve the critical SelfRemove proposal and its room relays.
            b.coldRestart()
            assertTrue(b.stores.loadPendingCriticalOutboxEvents().any { it.eventId == selfRemoveId })
            assertEquals(regularEntries.map { it.eventId }, b.stores.loadPendingOutboxEvents().map { it.eventId })

            // Once relays recover, tick() flushes the exact SelfRemove proposal to roomOnlyRelay and clears the critical outbox.
            b.allowAck = true
            b.router.tick()
            val publishedSelfRemove = b.publishedWithRelays.firstOrNull { (ev, _) -> ev.id == selfRemoveId }
            assertNotNull(publishedSelfRemove)
            assertTrue(normalizedRoomOnlyRelay in publishedSelfRemove.second)
            assertTrue(b.stores.loadPendingCriticalOutboxEvents().isEmpty())

            // Full critical outbox defers recognized hidden events cleanly (never returning false) and aborts local leave.
            val dave = KeyPair()
            val daveNode = DeviceNode(dave)
            daveNode.boot()
            val (accountKpEvent2, accountKpBundle2) = currentProfileKeyPackageEventFor(account)
            val accountKp2 = seedPeerProfileAndKeyPackage(daveNode, a.owner, accountKpEvent2 to accountKpBundle2)
            val aBeforeRoom2 = a.acked.size
            val room2Id = daveNode.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
                name = "Full Critical Outbox Guard",
                creator = dave,
                peerPublicKey = a.owner,
                peerKeyPackage = accountKp2,
                relays = listOf(roomOnlyRelay),
            )
            val welcomePayload2 = daveNode.db.giftWrapPayloadDao().getByKinds(listOf(444)).last()
            val (_, room2RoutingId) = a.manager.groupManager.processWelcome(
                Base64.decode(welcomePayload2.content),
                accountKpBundle2,
            )
            assertNotNull(a.engine.groupFor(room2RoutingId))
            a.router.onRoomAdmitted(room2RoutingId, founded = false)
            a.router.tick()
            exchangeDeviceTraffic(a, b, aBeforeRoom2)
            assertNotNull(b.engine.groupFor(room2RoutingId))

            b.allowAck = false
            val criticalEntries = (1..DeviceGroupStores.MAX_CRITICAL_OUTBOX_EVENTS).map { idx ->
                val ev = signer.sign<GroupEvent>(
                    createdAt = b.now + 1000L + idx,
                    kind = GroupEvent.KIND,
                    tags = arrayOf(arrayOf("h", room2RoutingId)),
                    content = "critical-$idx",
                )
                PendingDeviceGroupEvent(ev.id, room2RoutingId, ev.toJson())
            }
            b.stores.enqueuePendingCriticalOutboxEvents(criticalEntries)

            val aBeforeLeave2 = a.acked.size
            a.router.beforeRoomLeave(room2RoutingId)
            val declineEvent2 = a.acked.drop(aBeforeLeave2).filterIsInstance<GroupEvent>().first { ev ->
                ev.tags.any { tag -> tag.firstOrNull() == "h" && tag.getOrNull(1) == deviceGroupId }
            }
            assertEquals(
                DeviceGroupRouter.GroupEventIngressResult.RETRY_LATER,
                b.router.onGroupEventIngress(declineEvent2),
                "Recognized hidden event under full critical outbox must request retry, never fall through",
            )
            assertNotNull(b.manager.groupManager.getGroup(room2RoutingId))
            assertTrue(deviceGroupId.lowercase() in b.stores.loadPendingCatchupSince())

            // Local MarmotOutboundDao.leave must fail before leaveTx runs when critical outbox cannot reserve capacity.
            val localRoom2 = assertNotNull(b.db.chatRoomDao().findChatRoomById(room2Id))
            assertNotNull(runCatching { b.db.marmotOutboundDao().leave(localRoom2) }.exceptionOrNull())
            assertNotNull(b.manager.groupManager.getGroup(room2RoutingId))
            assertNull(b.db.chatRoomDao().findChatRoomById(room2Id)?.chatRoom?.leftGroupAt)
            assertEquals(criticalEntries.map { it.eventId }, b.stores.loadPendingCriticalOutboxEvents().map { it.eventId })

            // After cold restart, pending_catchup_since survives until relays recover and tick() queues catch-up sync,
            // and retryNeeded stays armed while catch-up requests remain pending.
            b.coldRestart()
            assertTrue(deviceGroupId.lowercase() in b.stores.loadPendingCatchupSince())
            b.allowAck = true
            b.router.tick()
            val catchupReq = b.db.synchronizeNostrEventRequestDao().getAll().firstOrNull { req ->
                req.purpose == DeviceGroupRouter.DEVICE_GROUP_CATCHUP_PURPOSE &&
                    req.status == "pending" &&
                    req.ownerPublicKey.equals(b.owner, ignoreCase = true)
            }
            assertNotNull(catchupReq)
            assertTrue(
                catchupReq.synchronizationFilters.any { filter ->
                    filter.tags?.get("h")?.any { it.equals(deviceGroupId, ignoreCase = true) } == true
                },
            )
            assertTrue(deviceGroupId.lowercase() in b.stores.loadPendingCatchupSince())

            // Redelivered decline from catch-up leaves room2 cleanly, completes the request, and clears catch-up debt.
            b.db.synchronizeNostrEventRequestDao().upsert(catchupReq.copy(status = "processed"))
            assertEquals(
                DeviceGroupRouter.GroupEventIngressResult.HANDLED,
                b.router.onGroupEventIngress(declineEvent2),
            )
            b.router.tick()
            assertTrue(b.stores.loadPendingCatchupSince().isEmpty())
            assertNull(b.manager.groupManager.getGroup(room2RoutingId))
            assertTrue(b.stores.loadPendingCriticalOutboxEvents().isEmpty())
            val replayedSelfRemove = b.publishedWithRelays.firstOrNull { (ev, relays) ->
                ev.tags.any { tag -> tag.firstOrNull() == "h" && tag.getOrNull(1) == room2RoutingId } &&
                    normalizedRoomOnlyRelay in relays
            }
            assertNotNull(replayedSelfRemove)
        }

    @Test
    fun staleRejectionEvictionNeverDeletesFreshlyRematerializedRoom() = runBlocking<Unit> {
        val account = KeyPair()
        val b = DeviceNode(account)
        b.boot()

        val roomId = "b".repeat(64)
        val created = MarmotGroupFactory.create(
            creator = account,
            roomId = roomId,
            name = "Rematerialized Room",
            description = null,
            adminPublicKeys = listOf(b.owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        b.db.confederationCeremonyDao().upsertConfederation(
            Confederation(
                id = roomId,
                publicKey = roomId,
                proposalId = "0".repeat(64),
                ceremonyId = "ceremony-stale",
                name = "Confederation",
                roster = "{}",
                keyState = "00",
                genesis = "00",
                configSeq = 0L,
                rosterHash = "1".repeat(64),
                keyStateHash = "2".repeat(64),
                recoveryPackages = "{}",
            ),
        )
        val routedStore = b.engine.store as RoutedMlsGroupStateStore
        assertNotNull(runCatching { b.manager.groupManager.adoptGroup(created.routingId, created.group) }.exceptionOrNull())
        val gen = assertNotNull(routedStore.snapshotRejectedMaterializations()[created.routingId.lowercase()])

        // Simulate concurrent rematerialization after rejection snapshot was captured.
        b.db.useWriterConnection { conn ->
            conn.usePrepared("DELETE FROM Confederation WHERE id = '$roomId'") { it.step() }
        }
        assertTrue(
            SiblingRoomMaterializer.materialize(
                database = b.db,
                ownerPublicKey = b.owner,
                routingId = created.routingId,
                stateBytes = created.group.saveState().encodeTls(),
            ),
        )
        assertNotNull(b.db.chatRoomDao().findChatRoomById(roomId)?.chatRoom?.mlsGroupState)

        val evictionCtx = RoutedMlsGroupStateStore.RejectedEvictionContext(
            routingId = created.routingId.lowercase(),
            expectedGeneration = gen,
        )
        withContext(evictionCtx) {
            b.manager.groupManager.removeGroupState(created.routingId)
        }
        assertTrue(evictionCtx.foundPersistedRoom)
        assertNotNull(
            b.db.chatRoomDao().findChatRoomById(roomId)?.chatRoom?.mlsGroupState,
            "Stale rejection eviction must never null freshly rematerialized ChatRoom MLS state",
        )
        assertNotNull(b.engine.groupFor(created.routingId))
    }

    @Test
    fun retirementDrainPreservesInFlightCriticalOutboxEnqueueAndEnforcesByteBudget() = runBlocking<Unit> {
        val bDir = tempFolder.newFolder("retire-drain-b")
        JvmKeyStore.lock()
        JvmKeyStore.unlock("phase3a-test".toCharArray(), bDir)

        val account = KeyPair()
        val a = DeviceNode(account)
        val b = DeviceNode(account, dbDir = bDir)
        a.boot()
        b.boot()
        pairAndLink(a, b)

        val bAfterLink = b.acked.size
        b.router.tick()
        exchangeDeviceTraffic(b, a, bAfterLink)

        val carol = KeyPair()
        val carolNode = DeviceNode(carol)
        carolNode.boot()
        val roomOnlyRelay = "wss://retire-room.relay.invalid"
        val normalizedRoomRelay = assertNotNull(RelayUrlNormalizer.normalizeOrNull(roomOnlyRelay))
        val (accountKpEvent, accountKpBundle) = currentProfileKeyPackageEventFor(account)
        val accountKp = seedPeerProfileAndKeyPackage(carolNode, a.owner, accountKpEvent to accountKpBundle)
        val aBeforeRoom = a.acked.size
        carolNode.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Retirement Drain Leave Room",
            creator = carol,
            peerPublicKey = a.owner,
            peerKeyPackage = accountKp,
            relays = listOf(roomOnlyRelay),
        )
        val welcomePayload = carolNode.db.giftWrapPayloadDao().getByKinds(listOf(444)).last()
        val (_, routingId) = a.manager.groupManager.processWelcome(
            Base64.decode(welcomePayload.content),
            accountKpBundle,
        )
        a.router.onRoomAdmitted(routingId, founded = false)
        a.router.tick()
        exchangeDeviceTraffic(a, b, aBeforeRoom)
        assertNotNull(b.engine.groupFor(routingId))

        b.allowAck = false
        val deviceGroupId = assertNotNull(b.manager.deviceGroups!!.deviceGroupNostrId())
        val aBeforeLeave = a.acked.size
        a.router.beforeRoomLeave(routingId)
        val declineEvent = a.acked.drop(aBeforeLeave).filterIsInstance<GroupEvent>().first { ev ->
            ev.tags.any { tag -> tag.firstOrNull() == "h" && tag.getOrNull(1) == deviceGroupId }
        }

        // Start awaitDrained() concurrently right before critical outbox persistence commits.
        var drainJob: kotlinx.coroutines.Job? = null
        b.router.beforeCriticalOutboxPersistHookForTest = {
            if (drainJob == null) {
                drainJob = launch(Dispatchers.Default) {
                    b.engine.awaitDrained()
                }
                while (b.engine.isActive) {
                    delay(5)
                }
            }
        }
        assertTrue(b.router.onGroupEvent(declineEvent))
        drainJob?.join()
        b.router.beforeCriticalOutboxPersistHookForTest = null

        val persisted = b.stores.loadPendingCriticalOutboxEvents()
        assertTrue(persisted.any { it.nostrGroupId.equals(routingId, ignoreCase = true) })
        val savedEntry = persisted.first { it.nostrGroupId.equals(routingId, ignoreCase = true) }

        // Post-drain writes to retired stores must remain fail-closed.
        assertNotNull(
            runCatching { b.stores.enqueuePendingCriticalOutboxEvents(listOf(savedEntry), allowDuringDrain = true) }
                .exceptionOrNull(),
        )

        // Byte-budget overflow is rejected without evicting previously persisted entries.
        b.coldRestart()
        val signer = NostrSignerInternal(account)
        val largeEv1 = signer.sign<GroupEvent>(
            createdAt = b.now + 5000L,
            kind = GroupEvent.KIND,
            tags = arrayOf(arrayOf("h", deviceGroupId)),
            content = "x".repeat(2_500_000),
        )
        val largeEv2 = signer.sign<GroupEvent>(
            createdAt = b.now + 5001L,
            kind = GroupEvent.KIND,
            tags = arrayOf(arrayOf("h", deviceGroupId)),
            content = "y".repeat(2_500_000),
        )
        b.stores.enqueuePendingOutboxEvents(
            listOf(PendingDeviceGroupEvent(largeEv1.id, deviceGroupId, largeEv1.toJson())),
        )
        assertNotNull(
            runCatching {
                b.stores.enqueuePendingOutboxEvents(
                    listOf(PendingDeviceGroupEvent(largeEv2.id, deviceGroupId, largeEv2.toJson())),
                )
            }.exceptionOrNull(),
        )
        assertTrue(b.stores.loadPendingOutboxEvents().any { it.eventId == largeEv1.id })

        b.allowAck = true
        b.router.tick()
        val published = b.publishedWithRelays.firstOrNull { (ev, _) -> ev.id == savedEntry.eventId }
        assertNotNull(published)
        assertTrue(normalizedRoomRelay in published.second)
        assertTrue(b.stores.loadPendingCriticalOutboxEvents().isEmpty())
    }

    @Test
    fun catchupWatermarkResistsSpamAndSchedulesDurableRetryForBackpressureAndUndecryptable() = runBlocking<Unit> {
        val account = KeyPair()
        val a = DeviceNode(account)
        val b = DeviceNode(account, maxCriticalOutboxShards = 1)
        a.boot()
        b.boot()
        pairAndLink(a, b)

        val bAfterLink = b.acked.size
        b.router.tick()
        exchangeDeviceTraffic(b, a, bAfterLink)

        val carol = KeyPair()
        val carolNode = DeviceNode(carol)
        carolNode.boot()
        val (accountKpEvent, accountKpBundle) = currentProfileKeyPackageEventFor(account)
        val accountKp = seedPeerProfileAndKeyPackage(carolNode, a.owner, accountKpEvent to accountKpBundle)
        val aBeforeRoom = a.acked.size
        carolNode.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Catchup Watermark Room",
            creator = carol,
            peerPublicKey = a.owner,
            peerKeyPackage = accountKp,
            relays = listOf("wss://relay.invalid"),
        )
        val welcomePayload = carolNode.db.giftWrapPayloadDao().getByKinds(listOf(444)).last()
        val (_, routingId) = a.manager.groupManager.processWelcome(
            Base64.decode(welcomePayload.content),
            accountKpBundle,
        )
        a.router.onRoomAdmitted(routingId, founded = false)
        a.router.tick()
        exchangeDeviceTraffic(a, b, aBeforeRoom)
        assertNotNull(b.engine.groupFor(routingId))

        val deviceGroupId = assertNotNull(b.manager.deviceGroups!!.deviceGroupNostrId())
        val signer = NostrSignerInternal(account)

        // Fill critical outbox on shard 1 so inbound device-group events hit capacity backpressure.
        b.allowAck = false
        val criticalFill = (1..DeviceGroupStores.MAX_CRITICAL_OUTBOX_EVENTS_PER_SHARD).map { idx ->
            val ev = signer.sign<GroupEvent>(
                createdAt = b.now + 100L + idx,
                kind = GroupEvent.KIND,
                tags = arrayOf(arrayOf("h", routingId)),
                content = "crit-$idx",
            )
            PendingDeviceGroupEvent(ev.id, routingId, ev.toJson())
        }
        b.stores.enqueuePendingCriticalOutboxEvents(criticalFill)

        // 130 forged events (including epoch=0 backdate) stay O(1) in pending_catchup_since and never
        // index into NostrEvent or mark SynchronizeNostrEventRequest "processed".
        val spammer = NostrSignerInternal(KeyPair())
        repeat(130) { idx ->
            val forged = spammer.sign<GroupEvent>(
                createdAt = if (idx == 0) 0L else b.now + 1000L + idx,
                kind = GroupEvent.KIND,
                tags = arrayOf(arrayOf("h", deviceGroupId)),
                content = "Zm9yZ2VkLXNwYW0t$idx",
            )
            assertEquals(
                DeviceGroupRouter.GroupEventIngressResult.RETRY_LATER,
                b.router.onGroupEventIngress(forged),
            )
            if (idx == 0) {
                val syncReq = SynchronizeNostrEventRequest(
                    purpose = "spam-check",
                    relayURL = "wss://relay.invalid",
                    level = 0,
                    synchronizationFilters = emptyArray(),
                )
                b.db.synchronizeNostrEventRequestDao().upsert(syncReq)
                val nostrEv = NostrEvent(
                    id = forged.id,
                    content = forged.content,
                    kind = GroupEvent.KIND,
                    tags = forged.tags,
                    createdAt = Instant.fromEpochSeconds(forged.createdAt),
                    sig = forged.sig,
                    pubKey = forged.pubKey,
                )
                b.nostrRepository.saveNostrEvent(
                    nostrEvent = nostrEv,
                    synchronizeNostrEventRequest = syncReq,
                    synchronizationRelayURLs = listOf("wss://relay.invalid"),
                    activeKeyPair = account,
                )
                assertNull(b.db.nostrEventDao().getNostrEventById(forged.id))
                assertEquals(
                    "pending",
                    b.db.synchronizeNostrEventRequestDao().getAll().firstOrNull { it.id == syncReq.id }?.status,
                )
            }
        }
        val spamWatermarks = b.stores.loadPendingCatchupSince()
        assertEquals(1, spamWatermarks.size)
        val recordedSince = assertNotNull(spamWatermarks[deviceGroupId.lowercase()])
        assertTrue(recordedSince >= b.now - 7 * 24 * 60 * 60L)
        assertTrue(recordedSince <= b.now)

        // Recover critical outbox: capacity-originated debt stays armed across EOSE until delivered or exhausted.
        b.allowAck = true
        b.router.tick()
        val reqDao = b.db.synchronizeNostrEventRequestDao()
        repeat(3) {
            reqDao.getAll()
                .filter { it.purpose == DeviceGroupRouter.DEVICE_GROUP_CATCHUP_PURPOSE && it.status == "pending" }
                .forEach { reqDao.upsert(it.copy(status = "complete")) }
            b.now += 1_000L
            b.router.tick()
        }
        assertTrue(b.stores.loadPendingCatchupSince().isEmpty())
        b.now += 1_000L // advance past cooldown before standalone UndecryptableOuter check

        // Normal (non-backpressured) UndecryptableOuter also returns RETRY_LATER and schedules durable catch-up.
        val undecryptable = spammer.sign<GroupEvent>(
            createdAt = b.now - 120L,
            kind = GroupEvent.KIND,
            tags = arrayOf(arrayOf("h", deviceGroupId)),
            content = "bm90LWtleWVkLWZvci11cw==",
        )
        assertEquals(
            DeviceGroupRouter.GroupEventIngressResult.RETRY_LATER,
            b.router.onGroupEventIngress(undecryptable),
        )
        val recordedAfterUndecryptable = assertNotNull(b.stores.loadPendingCatchupSince()[deviceGroupId.lowercase()])
        assertTrue(recordedAfterUndecryptable <= undecryptable.createdAt)
        b.now += 30L
        b.router.tick()
        assertTrue(
            reqDao.getAll().any { req ->
                req.purpose == DeviceGroupRouter.DEVICE_GROUP_CATCHUP_PURPOSE &&
                    req.status == "pending" &&
                    req.synchronizationFilters.any { f ->
                        val s = f.since?.epochSeconds
                        s != null && s <= undecryptable.createdAt - 5L
                    }
            },
        )
        // Exhaust retry budget for the standalone undecryptable event so retryNeeded settles before malformedInner check.
        repeat(3) {
            reqDao.getAll()
                .filter { it.purpose == DeviceGroupRouter.DEVICE_GROUP_CATCHUP_PURPOSE && it.status == "pending" }
                .forEach { reqDao.upsert(it.copy(status = "complete")) }
            b.now += 1_000L
            b.router.tick()
        }
        assertTrue(b.stores.loadPendingCatchupSince().isEmpty())
        b.now += 1_000L // advance past cooldown before standalone UndecryptableOuter check

        // Malformed inner MLS payload (valid outer encryption, non-proposal Failure) is consumed as HANDLED
        // and does NOT record a permanent retryable catch-up watermark.
        val outerKey = b.manager.groupManager.exporterSecret(deviceGroupId)
        val malformedInner = spammer.sign<GroupEvent>(
            createdAt = b.now,
            kind = GroupEvent.KIND,
            tags = arrayOf(arrayOf("h", deviceGroupId)),
            content = GroupEventEncryption.encrypt("malformed-mls-bytes".encodeToByteArray(), outerKey),
        )
        assertEquals(
            DeviceGroupRouter.GroupEventIngressResult.HANDLED,
            b.router.onGroupEventIngress(malformedInner),
        )
        assertTrue(b.stores.loadPendingCatchupSince().isEmpty())

        // Simulated undurable critical outbox failure on real decline returns RETRY_LATER and records watermark.
        val aBeforeLeave = a.acked.size
        a.router.beforeRoomLeave(routingId)
        val declineEvent = a.acked.drop(aBeforeLeave).filterIsInstance<GroupEvent>().first { ev ->
            ev.tags.any { tag -> tag.firstOrNull() == "h" && tag.getOrNull(1) == deviceGroupId }
        }
        b.router.beforeCriticalOutboxPersistHookForTest = {
            throw IllegalStateException("simulated persist failure")
        }
        assertEquals(
            DeviceGroupRouter.GroupEventIngressResult.RETRY_LATER,
            b.router.onGroupEventIngress(declineEvent),
        )
        assertTrue(deviceGroupId.lowercase() in b.stores.loadPendingCatchupSince())

        b.router.beforeCriticalOutboxPersistHookForTest = null
        b.now += 30L
        b.router.tick()
        assertNull(b.manager.groupManager.getGroup(routingId))
        // EOSE alone does not clear capacity-originated debt until the event itself arrives or retries exhaust.
        reqDao.getAll()
            .filter { it.purpose == DeviceGroupRouter.DEVICE_GROUP_CATCHUP_PURPOSE && it.status == "pending" }
            .forEach { reqDao.upsert(it.copy(status = "complete")) }
        b.router.tick()
        assertTrue(deviceGroupId.lowercase() in b.stores.loadPendingCatchupSince())
        // Redelivering declineEvent produces Ignored("already ingested") and clears the capacity-deferred target cleanly.
        assertEquals(
            DeviceGroupRouter.GroupEventIngressResult.HANDLED,
            b.router.onGroupEventIngress(declineEvent),
        )
        b.router.tick()
        assertTrue(b.stores.loadPendingCatchupSince().isEmpty())
    }

    @Test
    fun capacitySkippedRoomAdmissionPersistsAcrossColdRestartAndReplaysOnTickAndLeave() = runBlocking<Unit> {
        val bDir = tempFolder.newFolder("pending-admit-b")
        JvmKeyStore.lock()
        JvmKeyStore.unlock("phase3a-test".toCharArray(), bDir)

        val account = KeyPair()
        val a = DeviceNode(account)
        val b = DeviceNode(account, dbDir = bDir, maxCriticalOutboxShards = 1)
        a.boot()
        b.boot()
        pairAndLink(a, b)

        val bAfterLink = b.acked.size
        b.router.tick()
        exchangeDeviceTraffic(b, a, bAfterLink)

        val room1 = MarmotGroupFactory.create(
            creator = account,
            roomId = "c".repeat(64),
            name = "Skipped Admission Room 1",
            description = null,
            adminPublicKeys = listOf(b.owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        b.manager.groupManager.adoptGroup(room1.routingId, room1.group)

        val signer = NostrSignerInternal(account)
        b.allowAck = false
        val fullCritical = (1..DeviceGroupStores.MAX_CRITICAL_OUTBOX_EVENTS_PER_SHARD).map { idx ->
            val ev = signer.sign<GroupEvent>(
                createdAt = b.now + 500L + idx,
                kind = GroupEvent.KIND,
                tags = arrayOf(arrayOf("h", room1.routingId)),
                content = "full-$idx",
            )
            PendingDeviceGroupEvent(ev.id, room1.routingId, ev.toJson())
        }
        b.stores.enqueuePendingCriticalOutboxEvents(fullCritical)

        // onRoomAdmitted skipped due to capacity -> persists across cold restart and blocks beforeRoomLeave.
        b.router.onRoomAdmitted(room1.routingId, founded = false)
        assertTrue(b.stores.loadPendingRoomAdmissions().any { it.routingId == room1.routingId.lowercase() })

        b.coldRestart()
        assertTrue(b.stores.loadPendingRoomAdmissions().any { it.routingId == room1.routingId.lowercase() })
        assertNotNull(runCatching { b.router.beforeRoomLeave(room1.routingId) }.exceptionOrNull())

        // Once capacity recovers, tick() replays pending admission and sets invitation generation so leave emits.
        b.allowAck = true
        b.router.tick()
        assertTrue(b.stores.loadPendingRoomAdmissions().isEmpty())
        val mlsId1 = room1.group.groupId.toHexKey()
        val gen1 = assertNotNull(b.stores.accountSync.load()?.generations?.get(mlsId1))

        // Advancing GroupContext (e.g. a later Add/Commit) must recompute generation rather than keeping gen1.
        b.manager.selfUpdate(room1.routingId, listOf(assertNotNull(RelayUrlNormalizer.normalizeOrNull("wss://relay.invalid"))))
        b.router.onRoomAdmitted(room1.routingId, founded = false)
        val gen2 = assertNotNull(b.stores.accountSync.load()?.generations?.get(mlsId1))
        val expectedGen2 = InvitationGeneration.compute(
            b.keys.pubKey,
            assertNotNull(b.manager.groupManager.getGroup(room1.routingId)).saveState().groupContext.toTlsBytes(),
        ).toHexKey()
        assertEquals(expectedGen2, gen2)
        assertTrue(gen2 != gen1, "Later GroupContext change must update InvitationGeneration")

        val bBeforeLeave1 = b.acked.size
        b.router.beforeRoomLeave(room1.routingId)
        val deviceGroupId = assertNotNull(b.manager.deviceGroups!!.deviceGroupNostrId())
        assertTrue(
            b.acked.drop(bBeforeLeave1).filterIsInstance<GroupEvent>().any { ev ->
                ev.tags.any { tag -> tag.firstOrNull() == "h" && tag.getOrNull(1) == deviceGroupId }
            },
        )
    }

    @Test
    fun shardedCriticalOutboxHandles260EntriesAnd260ActiveRoomsAcrossRestart() = runBlocking<Unit> {
        val bDir = tempFolder.newFolder("sharded-crit-b")
        JvmKeyStore.lock()
        JvmKeyStore.unlock("phase3a-test".toCharArray(), bDir)

        val account = KeyPair()
        val a = DeviceNode(account)
        val b = DeviceNode(account, dbDir = bDir)
        a.boot()
        b.boot()
        pairAndLink(a, b)

        val bAfterLink = b.acked.size
        b.router.tick()
        exchangeDeviceTraffic(b, a, bAfterLink)

        val carol = KeyPair()
        val carolNode = DeviceNode(carol)
        carolNode.boot()
        val (accountKpEvent, accountKpBundle) = currentProfileKeyPackageEventFor(account)
        val accountKp = seedPeerProfileAndKeyPackage(carolNode, a.owner, accountKpEvent to accountKpBundle)
        val aBeforeRoom = a.acked.size
        carolNode.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Shared Chat Under 260 Rooms",
            creator = carol,
            peerPublicKey = a.owner,
            peerKeyPackage = accountKp,
            relays = listOf("wss://relay.invalid"),
        )
        val welcomePayload = carolNode.db.giftWrapPayloadDao().getByKinds(listOf(444)).last()
        val (_, targetRoutingId) = a.manager.groupManager.processWelcome(
            Base64.decode(welcomePayload.content),
            accountKpBundle,
        )
        a.router.onRoomAdmitted(targetRoutingId, founded = false)
        a.router.tick()
        exchangeDeviceTraffic(a, b, aBeforeRoom)
        assertNotNull(b.engine.groupFor(targetRoutingId))

        // Adopt 260 additional ordinary rooms and enqueue 260 critical outbox events (spanning 2 shards).
        repeat(260) { idx ->
            val roomId = idx.toString(16).padStart(64, '0')
            val extra = MarmotGroupFactory.create(
                creator = account,
                roomId = roomId,
                name = "Ordinary Room $idx",
                description = null,
                adminPublicKeys = listOf(b.owner),
                relays = listOf("wss://relay.invalid"),
                profile = MarmotProfile.CURRENT,
            )
            b.manager.groupManager.adoptGroup(extra.routingId, extra.group)
        }
        val signer = NostrSignerInternal(account)
        b.allowAck = false
        val manyCritical = (1..260).map { idx ->
            val ev = signer.sign<GroupEvent>(
                createdAt = b.now + 700L + idx,
                kind = GroupEvent.KIND,
                tags = arrayOf(arrayOf("h", targetRoutingId)),
                content = "shard-crit-$idx",
            )
            PendingDeviceGroupEvent(ev.id, targetRoutingId, ev.toJson())
        }
        b.stores.enqueuePendingCriticalOutboxEvents(manyCritical)
        assertEquals(260, b.stores.pendingCriticalOutboxCount())
        assertNotNull(
            b.db.marmotDeviceGroupBlobDao().get(b.owner, "pending_critical_outbox_events:0001"),
            "Overflow shard blob :0001 must be persisted beyond 256 critical items",
        )

        // Cold restart runs preflightRecovery across shard 0 + shard :0001.
        b.coldRestart()
        assertEquals(260, b.stores.pendingCriticalOutboxCount())

        // Single-shard ACK removal on shard 0 must leave overflow shard :0001 untouched.
        val shard1Before = assertNotNull(
            b.db.marmotDeviceGroupBlobDao().get(b.owner, "pending_critical_outbox_events:0001"),
        )
        b.stores.removePendingCriticalOutboxEvent(manyCritical.first().eventId)
        val shard1After = assertNotNull(
            b.db.marmotDeviceGroupBlobDao().get(b.owner, "pending_critical_outbox_events:0001"),
        )
        assertEquals(shard1Before.bytes.size, shard1After.bytes.size)
        assertTrue(shard1Before.bytes.contentEquals(shard1After.bytes))

        // Even with 260 rooms and shard 0 holding 255 items, inbound decline processes immediately (no 253-room cliff).
        val deviceGroupId = assertNotNull(b.manager.deviceGroups!!.deviceGroupNostrId())
        val aBeforeLeave = a.acked.size
        a.router.beforeRoomLeave(targetRoutingId)
        val declineEvent = a.acked.drop(aBeforeLeave).filterIsInstance<GroupEvent>().first { ev ->
            ev.tags.any { tag -> tag.firstOrNull() == "h" && tag.getOrNull(1) == deviceGroupId }
        }
        assertEquals(
            DeviceGroupRouter.GroupEventIngressResult.HANDLED,
            b.router.onGroupEventIngress(declineEvent),
        )
        assertTrue(b.stores.loadPendingCatchupSince().isEmpty())

        b.allowAck = true
        b.router.tick()
        assertTrue(b.stores.loadPendingCriticalOutboxEvents().isEmpty())
        assertNull(b.db.marmotDeviceGroupBlobDao().get(b.owner, "pending_critical_outbox_events"))
        assertNull(b.db.marmotDeviceGroupBlobDao().get(b.owner, "pending_critical_outbox_events:0001"))
    }

    @Test
    fun productionIdentityRetirementPreservesInFlightDrainWriteEvenAfterCanceledDrainRetry() = runBlocking<Unit> {
        val bDir = tempFolder.newFolder("prod-retire-drain-b")
        JvmKeyStore.lock()
        JvmKeyStore.unlock("phase3a-test".toCharArray(), bDir)

        val account = KeyPair()
        val a = DeviceNode(account)
        val b = DeviceNode(account, dbDir = bDir)
        a.boot()
        b.boot()
        pairAndLink(a, b)

        val bAfterLink = b.acked.size
        b.router.tick()
        exchangeDeviceTraffic(b, a, bAfterLink)

        val carol = KeyPair()
        val carolNode = DeviceNode(carol)
        carolNode.boot()
        val (accountKpEvent, accountKpBundle) = currentProfileKeyPackageEventFor(account)
        val accountKp = seedPeerProfileAndKeyPackage(carolNode, a.owner, accountKpEvent to accountKpBundle)
        val aBeforeRoom = a.acked.size
        carolNode.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Production Retirement Room",
            creator = carol,
            peerPublicKey = a.owner,
            peerKeyPackage = accountKp,
            relays = listOf("wss://relay.invalid"),
        )
        val welcomePayload = carolNode.db.giftWrapPayloadDao().getByKinds(listOf(444)).last()
        val (_, routingId) = a.manager.groupManager.processWelcome(
            Base64.decode(welcomePayload.content),
            accountKpBundle,
        )
        a.router.onRoomAdmitted(routingId, founded = false)
        a.router.tick()
        exchangeDeviceTraffic(a, b, aBeforeRoom)
        assertNotNull(b.engine.groupFor(routingId))

        b.allowAck = false
        val deviceGroupId = assertNotNull(b.manager.deviceGroups!!.deviceGroupNostrId())
        val aBeforeLeave = a.acked.size
        a.router.beforeRoomLeave(routingId)
        val declineEvent = a.acked.drop(aBeforeLeave).filterIsInstance<GroupEvent>().first { ev ->
            ev.tags.any { tag -> tag.firstOrNull() == "h" && tag.getOrNull(1) == deviceGroupId }
        }

        val oldEngine = b.engine
        val hookEntered = CompletableDeferred<Unit>()
        val releaseHook = CompletableDeferred<Unit>()
        b.router.beforeCriticalOutboxPersistHookForTest = {
            hookEntered.complete(Unit)
            releaseHook.await()
        }

        val ingressJob = launch(Dispatchers.Default) {
            b.router.onGroupEventIngress(declineEvent)
        }
        hookEntered.await()

        // Production slot swap calls retireForDrain(), NOT cancelForWipe().
        b.db.prepareMarmotEngineForIdentity(deviceGroupOwner = null, identityToken = null, factory = null)
        assertFalse(oldEngine.isActive)

        // First drainRetiredEngines() is canceled deterministically once awaitDrained() reaches router.awaitIdle().
        val drainEnteredRouterIdle = CompletableDeferred<Unit>()
        oldEngine.beforeAwaitRouterIdleHookForTest = {
            drainEnteredRouterIdle.complete(Unit)
        }
        val firstDrain = launch(Dispatchers.Default) { b.db.drainRetiredEngines() }
        drainEnteredRouterIdle.await()
        yield()
        firstDrain.cancelAndJoin()
        oldEngine.beforeAwaitRouterIdleHookForTest = null

        val secondDrain = launch(Dispatchers.Default) { b.db.drainRetiredEngines() }
        releaseHook.complete(Unit)
        ingressJob.join()
        secondDrain.join()
        b.router.beforeCriticalOutboxPersistHookForTest = null

        // In-flight critical outbox write survived production retirement + canceled drain retry!
        val checkStores = DeviceGroupStores(b.db, b.owner)
        val saved = checkStores.loadPendingCriticalOutboxEvents()
        assertTrue(saved.any { it.nostrGroupId.equals(routingId, ignoreCase = true) })

        // Writes after completed drainRetiredEngines() must remain fail-closed.
        assertNotNull(
            runCatching { b.stores.enqueuePendingCriticalOutboxEvents(saved, allowDuringDrain = true) }
                .exceptionOrNull(),
        )
    }

    @Test
    fun regularOutboxByteBackpressureEnforcesByteCeilingWellBelow128Count() = runBlocking<Unit> {
        val account = KeyPair()
        val a = DeviceNode(account)
        val b = DeviceNode(account)
        a.boot()
        b.boot()
        pairAndLink(a, b)

        val deviceGroupId = assertNotNull(b.manager.deviceGroups!!.deviceGroupNostrId())
        val signer = NostrSignerInternal(account)
        b.allowAck = false
        // Two ~2.09 MB entries stay far below 128 items but leave <16 KiB of the 4 MiB snapshot budget.
        val big1 = signer.sign<GroupEvent>(
            createdAt = b.now + 800L,
            kind = GroupEvent.KIND,
            tags = arrayOf(arrayOf("h", deviceGroupId)),
            content = "a".repeat(2_090_000),
        )
        val big2 = signer.sign<GroupEvent>(
            createdAt = b.now + 801L,
            kind = GroupEvent.KIND,
            tags = arrayOf(arrayOf("h", deviceGroupId)),
            content = "b".repeat(2_090_000),
        )
        b.stores.enqueuePendingOutboxEvents(
            listOf(
                PendingDeviceGroupEvent(big1.id, deviceGroupId, big1.toJson()),
                PendingDeviceGroupEvent(big2.id, deviceGroupId, big2.toJson()),
            ),
        )
        assertEquals(2, b.stores.pendingOutboxCount())

        // Advance past retag interval so tick() would enqueue new regular traffic if not byte-backpressured.
        b.now += 7 * 60 * 60L
        b.router.tick()
        assertEquals(
            listOf(big1.id, big2.id),
            b.stores.loadPendingOutboxEvents().map { it.eventId },
            "Regular outbox byte backpressure must stop queueing new regular events once 4 MiB headroom is tight",
        )
    }

    @Test
    fun saveNostrEventHiddenGroupMarksRequestProcessedWithoutForeignKeyViolation() = runBlocking<Unit> {
        val account = KeyPair()
        val a = DeviceNode(account)
        val b = DeviceNode(account)
        a.boot()
        b.boot()
        pairAndLink(a, b)

        val deviceGroupId = assertNotNull(b.manager.deviceGroups!!.deviceGroupNostrId())
        val aBeforeRename = a.acked.size
        assertTrue(a.router.renameDevice(assertNotNull(a.router.state.value.ownSlot), "Relay Primary"))
        val hiddenGroupEvent = a.acked.drop(aBeforeRename).filterIsInstance<GroupEvent>().last { ev ->
            ev.tags.any { tag -> tag.firstOrNull() == "h" && tag.getOrNull(1) == deviceGroupId }
        }
        val nostrEvent = NostrEvent(
            id = hiddenGroupEvent.id,
            pubKey = hiddenGroupEvent.pubKey,
            kind = hiddenGroupEvent.kind,
            tags = hiddenGroupEvent.tags,
            content = hiddenGroupEvent.content,
            createdAt = Instant.fromEpochSeconds(hiddenGroupEvent.createdAt),
            updatedAt = Instant.fromEpochSeconds(hiddenGroupEvent.createdAt),
            sig = hiddenGroupEvent.sig,
        )
        val syncReq = SynchronizeNostrEventRequest(
            purpose = DeviceGroupRouter.DEVICE_GROUP_CATCHUP_PURPOSE,
            status = "sent",
            relayURL = "wss://relay.invalid",
            level = 0,
            synchronizationFilters = arrayOf(
                SynchronizationFilter(
                    kinds = arrayOf(GroupEvent.KIND),
                    tags = mapOf("h" to listOf(deviceGroupId)),
                ),
            ),
            ownerPublicKey = b.owner,
            createdAt = Instant.fromEpochSeconds(b.now),
            updatedAt = Instant.fromEpochSeconds(b.now),
        )
        b.db.synchronizeNostrEventRequestDao().insert(listOf(syncReq))

        b.nostrRepository.saveNostrEvent(
            nostrEvent = nostrEvent,
            synchronizeNostrEventRequest = syncReq,
            synchronizationRelayURLs = listOf("wss://relay.invalid"),
            activeKeyPair = account,
        )

        val storedReq = b.db.synchronizeNostrEventRequestDao().getByIds(listOf(syncReq.id)).single()
        assertEquals("processed", storedReq.status)
        assertNull(storedReq.nostrEventId, "Hidden device-group event must keep nostrEventId null so Room FK stays valid")
        assertNull(b.db.nostrEventDao().getNostrEventById(hiddenGroupEvent.id))
    }

    @Test
    fun catchupUsesProgressCursorRetainsDebtAcrossEoseAndCrashAndBoundsSpam() = runBlocking<Unit> {
        val account = KeyPair()
        val bDir = tempFolder.newFolder("catchup-debt-b")
        JvmKeyStore.lock()
        JvmKeyStore.unlock("phase3a-test".toCharArray(), bDir)
        val a = DeviceNode(account)
        val b = DeviceNode(account, dbDir = bDir)
        a.boot()
        b.boot()
        pairAndLink(a, b)

        val deviceGroupId = assertNotNull(b.manager.deviceGroups!!.deviceGroupNostrId())
        val aSlot = assertNotNull(a.router.state.value.ownSlot)
        val reqDao = b.db.synchronizeNostrEventRequestDao()

        // 1. Deliver an initial rename commit C0 so B has a trusted settled progress cursor.
        a.now += 100L
        b.now = a.now
        val beforeC0 = a.acked.size
        assertTrue(a.router.renameDevice(aSlot, "Alpha-0"))
        val c0 = a.acked.drop(beforeC0).filterIsInstance<GroupEvent>().last()
        assertEquals(DeviceGroupRouter.GroupEventIngressResult.HANDLED, b.router.onGroupEventIngress(c0))
        val afterC0 = assertNotNull(b.stores.loadCatchupStates()[deviceGroupId.lowercase()])
        assertEquals(c0.createdAt, afterC0.settledCursorCreatedAt)
        assertFalse(afterC0.retryNeeded)

        // 2. Miss prerequisite C1 at t0+10, then deliver forged ancient undecryptable event + out-of-order C2 at t0+70.
        a.now += 10L
        val beforeC1 = a.acked.size
        assertTrue(a.router.renameDevice(aSlot, "Alpha-1"))
        val c1 = a.acked.drop(beforeC1).filterIsInstance<GroupEvent>().last()

        a.now += 60L
        b.now = a.now
        val beforeC2 = a.acked.size
        assertTrue(a.router.renameDevice(aSlot, "Alpha-2"))
        val c2 = a.acked.drop(beforeC2).filterIsInstance<GroupEvent>().last()

        val forgedSigner = NostrSignerInternal(KeyPair())
        val forgedAncient = forgedSigner.sign<GroupEvent>(
            createdAt = c0.createdAt - 50_000L,
            kind = GroupEvent.KIND,
            tags = arrayOf(arrayOf("h", deviceGroupId)),
            content = "dW5kZWNyeXB0YWJsZQ==",
        )
        assertEquals(DeviceGroupRouter.GroupEventIngressResult.RETRY_LATER, b.router.onGroupEventIngress(forgedAncient))
        assertEquals(DeviceGroupRouter.GroupEventIngressResult.RETRY_LATER, b.router.onGroupEventIngress(c2))

        // Settled cursor must not move backward to forged timestamp or forward to failed C2.
        val armed = assertNotNull(b.stores.loadCatchupStates()[deviceGroupId.lowercase()])
        assertEquals(c0.createdAt, armed.settledCursorCreatedAt)
        assertTrue(armed.retryNeeded)

        b.router.tick()
        val req1 = reqDao.getAll().last { it.purpose == DeviceGroupRouter.DEVICE_GROUP_CATCHUP_PURPOSE }
        assertEquals(c0.createdAt - 5L, req1.synchronizationFilters.single().since?.epochSeconds)

        // 3. Simulate in-flight "sent" crashed mid-sync across coldRestart, then EOSE ("complete") without missing events.
        reqDao.upsert(req1.copy(status = "sent"))
        b.coldRestart()
        val reqDaoAfterRestart = b.db.synchronizeNostrEventRequestDao()
        b.now += 1L
        b.router.tick()
        assertEquals("complete", reqDaoAfterRestart.getByIds(listOf(req1.id)).single().status)
        b.now += 60L
        b.router.tick()
        val req2 = reqDaoAfterRestart.getAll().last {
            it.purpose == DeviceGroupRouter.DEVICE_GROUP_CATCHUP_PURPOSE && it.id != req1.id && it.status == "pending"
        }
        // Even after EOSE ("complete"), retryNeeded stays true because C2/forged are still unresolved.
        reqDaoAfterRestart.upsert(req2.copy(status = "complete"))
        b.now += 310L
        b.router.tick()
        assertTrue(assertNotNull(b.stores.loadCatchupStates()[deviceGroupId.lowercase()]).retryNeeded)

        // 4. Deliver missing C1 -> unlocks epoch, clears C2 from unresolved; settle remaining forgedAncient retries.
        assertEquals(DeviceGroupRouter.GroupEventIngressResult.HANDLED, b.router.onGroupEventIngress(c1))
        assertEquals(DeviceGroupRouter.GroupEventIngressResult.HANDLED, b.router.onGroupEventIngress(c2))
        assertEquals("Alpha-2", b.router.state.value.otherDevices.firstOrNull { it.slot == aSlot }?.label)
        repeat(3) {
            reqDaoAfterRestart.getAll()
                .filter { it.purpose == DeviceGroupRouter.DEVICE_GROUP_CATCHUP_PURPOSE && it.status == "pending" }
                .forEach { reqDaoAfterRestart.upsert(it.copy(status = "complete")) }
            b.now += 1_000L
            b.router.tick()
        }
        assertFalse(b.stores.loadCatchupStates()[deviceGroupId.lowercase()]?.retryNeeded ?: false)
        b.now += 1_000L // exit cooldown from forgedAncient before starting step 5 spam test

        // 5. Repeat unchanged undecryptable spam until MAX_CATCHUP_RETRIES (3) exhausts; replay within cooldown
        // must not re-arm REQs, while arriving prerequisite Commit (or cooldown expiry) rearms cleanly.
        val spam = forgedSigner.sign<GroupEvent>(
            createdAt = b.now,
            kind = GroupEvent.KIND,
            tags = arrayOf(arrayOf("h", deviceGroupId)),
            content = "Zm9yZ2VkLXNwYW0=",
        )
        assertEquals(DeviceGroupRouter.GroupEventIngressResult.RETRY_LATER, b.router.onGroupEventIngress(spam))
        val backoffs = listOf(60L, 300L, 900L)
        backoffs.forEach { waitSecs ->
            b.router.tick()
            reqDaoAfterRestart.getAll()
                .filter { it.purpose == DeviceGroupRouter.DEVICE_GROUP_CATCHUP_PURPOSE && it.status == "pending" }
                .forEach { reqDaoAfterRestart.upsert(it.copy(status = "complete")) }
            val currentState = b.stores.loadCatchupStates()[deviceGroupId.lowercase()]
            if (currentState?.retryNeeded != true) return@forEach
            b.now += waitSecs
        }
        b.router.tick()
        val exhaustedSpamState = assertNotNull(b.stores.loadCatchupStates()[deviceGroupId.lowercase()])
        assertFalse(exhaustedSpamState.retryNeeded)
        assertTrue(b.now < exhaustedSpamState.nextRetryAt)
        val totalReqsAtExhaustion = reqDaoAfterRestart.getAll().count { it.purpose == DeviceGroupRouter.DEVICE_GROUP_CATCHUP_PURPOSE }
        assertEquals(DeviceGroupRouter.GroupEventIngressResult.RETRY_LATER, b.router.onGroupEventIngress(spam))
        b.router.tick()
        assertEquals(
            totalReqsAtExhaustion,
            reqDaoAfterRestart.getAll().count { it.purpose == DeviceGroupRouter.DEVICE_GROUP_CATCHUP_PURPOSE },
            "Repeated unchanged UndecryptableOuter within cooldown must not re-arm catch-up REQs",
        )

        // 6. When an out-of-order valid event exhausted 3 relay timeouts/EOSEs, a later prerequisite Commit OR
        // cooldown expiry (>900s) rearms it instead of silently discarding it; and min(settledCursor, unresolved)
        // keeps earlier unresolved events covered even when a later event moves settledCursorCreatedAt forward.
        b.now += 1_000L // exit step 5 spam cooldown before starting step 6
        a.now = b.now + 10L
        val beforePrereq = a.acked.size
        assertTrue(a.router.renameDevice(aSlot, "Alpha-Prereq"))
        val prereqCommit = a.acked.drop(beforePrereq).filterIsInstance<GroupEvent>().last()

        a.now += 10L
        val beforeDep = a.acked.size
        assertTrue(a.router.renameDevice(aSlot, "Alpha-Dependent"))
        val depCommit = a.acked.drop(beforeDep).filterIsInstance<GroupEvent>().last()
        b.now = a.now
        // Deliver depCommit out of order until exhausted, then deliver prereqCommit -> depCommit is rearmed!
        assertEquals(DeviceGroupRouter.GroupEventIngressResult.RETRY_LATER, b.router.onGroupEventIngress(depCommit))
        backoffs.forEach { waitSecs ->
            b.router.tick()
            reqDaoAfterRestart.getAll()
                .filter { it.purpose == DeviceGroupRouter.DEVICE_GROUP_CATCHUP_PURPOSE && it.status == "pending" }
                .forEach { reqDaoAfterRestart.upsert(it.copy(status = "complete")) }
            b.now += waitSecs
        }
        b.router.tick()
        assertTrue(
            b.stores.loadCatchupStates()[deviceGroupId.lowercase()]?.exhaustedEvents?.any { it.eventId == depCommit.id } == true,
        )
        // After cooldown expiry, re-seeing depCommit re-arms one recovery attempt instead of permanent block.
        b.now += 1_000L
        assertEquals(DeviceGroupRouter.GroupEventIngressResult.RETRY_LATER, b.router.onGroupEventIngress(depCommit))
        assertTrue(
            b.stores.loadCatchupStates()[deviceGroupId.lowercase()]?.unresolvedEvents?.any { it.eventId == depCommit.id } == true,
        )
        // Delivering prereqCommit rearms remaining unresolved + exhausted events cleanly and schedules immediate follow-up.
        assertEquals(DeviceGroupRouter.GroupEventIngressResult.HANDLED, b.router.onGroupEventIngress(prereqCommit))
        val afterPrereqState = assertNotNull(b.stores.loadCatchupStates()[deviceGroupId.lowercase()])
        assertTrue(afterPrereqState.retryNeeded)
        assertTrue(afterPrereqState.unresolvedEvents.any { it.eventId == depCommit.id })
        assertEquals(DeviceGroupRouter.GroupEventIngressResult.HANDLED, b.router.onGroupEventIngress(depCommit))
        assertEquals("Alpha-Dependent", b.router.state.value.otherDevices.firstOrNull { it.slot == aSlot }?.label)

        // Settled cursor must not skip an earlier missed unresolved event (settled > unresolved).
        repeat(3) {
            reqDaoAfterRestart.getAll()
                .filter { it.purpose == DeviceGroupRouter.DEVICE_GROUP_CATCHUP_PURPOSE && it.status == "pending" }
                .forEach { reqDaoAfterRestart.upsert(it.copy(status = "complete")) }
            b.now += 1_000L
            b.router.tick()
        }
        b.now += 1_000L
        val beforeSkip1 = a.acked.size
        assertTrue(a.router.renameDevice(aSlot, "Alpha-Skip-1"))
        val olderMissedPrereq = a.acked.drop(beforeSkip1).filterIsInstance<GroupEvent>().last()
        val beforeOlderDep = a.acked.size
        assertTrue(a.router.renameDevice(aSlot, "Alpha-Older-Dep"))
        val olderDep = a.acked.drop(beforeOlderDep).filterIsInstance<GroupEvent>().last()
        val signerAccount = NostrSignerInternal(account)
        val settledNow = assertNotNull(b.stores.loadCatchupStates()[deviceGroupId.lowercase()]?.settledCursorCreatedAt)
        val earlyCreatedAt = minOf(settledNow - 50L, olderDep.createdAt - 50L)
        val olderDepResigned = signerAccount.sign<GroupEvent>(
            createdAt = earlyCreatedAt,
            kind = GroupEvent.KIND,
            tags = arrayOf(arrayOf("h", deviceGroupId)),
            content = olderDep.content,
        )
        assertTrue(olderDepResigned.createdAt < settledNow)
        assertEquals(DeviceGroupRouter.GroupEventIngressResult.RETRY_LATER, b.router.onGroupEventIngress(olderDepResigned))
        // Attempt 1 anchors on settledNow - 5L; after Attempt 1 completes without resolving, Attempt 2 widens
        // to min(settledNow, olderDepResigned.createdAt) - 5L so the earlier window is never excluded.
        b.router.tick()
        reqDaoAfterRestart.getAll()
            .filter { it.purpose == DeviceGroupRouter.DEVICE_GROUP_CATCHUP_PURPOSE && it.status == "pending" }
            .forEach { reqDaoAfterRestart.upsert(it.copy(status = "complete")) }
        b.now += 60L
        b.router.tick()
        val olderReq = reqDaoAfterRestart.getAll().last {
            it.purpose == DeviceGroupRouter.DEVICE_GROUP_CATCHUP_PURPOSE && it.status == "pending"
        }
        assertEquals(olderDepResigned.createdAt - 5L, olderReq.synchronizationFilters.single().since?.epochSeconds)
        assertEquals(DeviceGroupRouter.GroupEventIngressResult.HANDLED, b.router.onGroupEventIngress(olderMissedPrereq))
        assertEquals(DeviceGroupRouter.GroupEventIngressResult.HANDLED, b.router.onGroupEventIngress(olderDepResigned))
    }

    @Test
    fun onRoomAdmittedFailsClosedWhenDurableStoreIsFull() = runBlocking<Unit> {
        val account = KeyPair()
        val bDir = tempFolder.newFolder("admit-fail-closed-b")
        JvmKeyStore.lock()
        JvmKeyStore.unlock("phase3a-test".toCharArray(), bDir)
        val b = DeviceNode(account, dbDir = bDir)
        b.boot()
        b.stores.maxPendingRoomAdmissionShards = 1
        for (i in 0 until DeviceGroupStores.MAX_PENDING_ROOM_ADMISSIONS_PER_SHARD) {
            val rid = (i + 1).toString(16).padStart(64, '0')
            assertTrue(b.stores.enqueuePendingRoomAdmission(PendingRoomAdmission(rid, founded = false)))
        }
        val extraRoom = MarmotGroupFactory.create(
            creator = account,
            roomId = "f".repeat(64),
            name = "Overflow Room",
            description = null,
            adminPublicKeys = listOf(b.owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        b.manager.groupManager.adoptGroup(extraRoom.routingId, extraRoom.group)
        val err = runCatching { b.router.onRoomAdmitted(extraRoom.routingId, founded = true) }.exceptionOrNull()
        assertNotNull(err, "onRoomAdmitted must fail closed rather than falling back to volatile memory when durable store is full")
    }

    @Test
    fun onRoomAdmittedPersistsBeforePrepareFailureAndShardsOver512Admissions() = runBlocking<Unit> {
        val account = KeyPair()
        val bDir = tempFolder.newFolder("admit-shard-b")
        JvmKeyStore.lock()
        JvmKeyStore.unlock("phase3a-test".toCharArray(), bDir)
        val a = DeviceNode(account)
        val b = DeviceNode(account, dbDir = bDir)
        a.boot()
        b.boot()
        pairAndLink(a, b)

        // Create room on B cleanly inside DB, then intercept onRoomAdmitted prepare hook before ensureRestored/groupFor.
        val room = MarmotGroupFactory.create(
            creator = account,
            roomId = "e".repeat(64),
            name = "Pre-Prepare Hook Room",
            description = null,
            adminPublicKeys = listOf(b.owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        b.manager.groupManager.adoptGroup(room.routingId, room.group)
        val routingId = room.routingId
        b.router.beforeRoomAdmittedPrepareHookForTest = {
            throw IllegalStateException("simulated prepare crash")
        }
        b.router.onRoomAdmitted(routingId, founded = true)
        assertTrue(
            b.stores.loadPendingRoomAdmissions().any { it.routingId.equals(routingId, ignoreCase = true) && it.founded },
            "PendingRoomAdmission must persist BEFORE prepare runs",
        )
        b.router.beforeRoomAdmittedPrepareHookForTest = null
        b.coldRestart()
        b.router.tick()
        assertTrue(
            b.stores.loadPendingRoomAdmissions().none { it.routingId.equals(routingId, ignoreCase = true) },
            "Cold restart + tick must replay and clear durable PendingRoomAdmission",
        )

        // Shard > 512 pending room admissions cleanly across shard 0 + shard :0001 and survive coldRestart/preflight.
        for (i in 0 until 520) {
            val rid = (i + 1).toString(16).padStart(64, '0')
            assertTrue(b.stores.enqueuePendingRoomAdmission(PendingRoomAdmission(rid, founded = i % 2 == 0)))
        }
        assertNotNull(b.db.marmotDeviceGroupBlobDao().get(b.owner, "pending_room_admissions"))
        assertNotNull(b.db.marmotDeviceGroupBlobDao().get(b.owner, "pending_room_admissions:0001"))

        b.coldRestart()
        b.stores.preflightRecovery(allowCanonicalizationWrite = false)
        assertEquals(520, b.stores.loadPendingRoomAdmissions().size)
    }

    @Test
    fun criticalOutboxShardIndexSettlesAffectedShardAcrossColdRestart() = runBlocking<Unit> {
        val account = KeyPair()
        val bDir = tempFolder.newFolder("critical-shard-index")
        JvmKeyStore.lock()
        JvmKeyStore.unlock("phase3a-test".toCharArray(), bDir)
        val b = DeviceNode(account, dbDir = bDir)
        b.boot()

        val gid = "a".repeat(64)
        val signer = NostrSignerInternal(account)
        val events = (0 until 520).map { i ->
            val ev = signer.sign<GroupEvent>(
                createdAt = b.now + i,
                kind = GroupEvent.KIND,
                tags = arrayOf(arrayOf("h", gid)),
                content = "shard-$i",
            )
            PendingDeviceGroupEvent(
                eventId = ev.id,
                nostrGroupId = gid,
                eventJson = ev.toJson(),
            )
        }
        b.stores.enqueuePendingCriticalOutboxEvents(events)
        assertEquals(520, b.stores.pendingCriticalOutboxCount())

        // Cold restart drops in-memory index, then removePendingCriticalOutboxEvent warms once and settles O(1) shards.
        b.coldRestart()
        for (i in 256 until 512) {
            b.stores.removePendingCriticalOutboxEvent(events[i].eventId)
        }
        assertNull(b.db.marmotDeviceGroupBlobDao().get(b.owner, "pending_critical_outbox_events:0001"))
        val remainingIds = b.stores.loadPendingCriticalOutboxEvents().mapTo(hashSetOf()) { it.eventId }
        assertEquals(264, remainingIds.size)
        assertTrue(events[0].eventId in remainingIds)
        assertTrue(events[512].eventId in remainingIds)
    }

    @Test
    fun endToEndSynchronizationViewModelPumpsDeviceGroupCatchupRequest() = runBlocking<Unit> {
        val account = KeyPair()
        val a = DeviceNode(account)
        val b = DeviceNode(account)
        a.boot()
        b.boot()
        pairAndLink(a, b)

        val deviceGroupId = assertNotNull(b.manager.deviceGroups!!.deviceGroupNostrId())
        val aSlot = assertNotNull(a.router.state.value.ownSlot)
        a.now += 50L
        b.now = a.now
        val beforeRename = a.acked.size
        assertTrue(a.router.renameDevice(aSlot, "Pumped Label"))
        val renameEvent = a.acked.drop(beforeRename).filterIsInstance<GroupEvent>().last()
        val wireNostrEvent = NostrEvent(
            id = renameEvent.id,
            pubKey = renameEvent.pubKey,
            kind = renameEvent.kind,
            tags = renameEvent.tags,
            content = renameEvent.content,
            createdAt = Instant.fromEpochSeconds(renameEvent.createdAt),
            updatedAt = Instant.fromEpochSeconds(renameEvent.createdAt),
            sig = renameEvent.sig,
        )

        val relayUrl = "wss://catchup.example/"
        val incoming = MutableSharedFlow<NostrIncomingMessage>(extraBufferCapacity = 16)
        val vmScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val prefsDir = tempFolder.newFolder("vm-prefs")
            val bKey = PrivateKey(account.privKey!!)
            val bIdentity = Identity.signing(
                id = bKey.publicKey().xOnly().toWalletId(),
                kind = IdentityKind.NostrSecret,
                nostrPrivateKey = bKey,
                userPrefs = UserPrefs(PreferenceDataStoreFactory.createWithPath { prefsDir.resolve("u.preferences_pb").path.toPath() }),
                internalPrefs = InternalPrefs(PreferenceDataStoreFactory.createWithPath { prefsDir.resolve("i.preferences_pb").path.toPath() }),
            )
            val activeIdentity = MutableStateFlow<Identity?>(null)
            val syncNostrRepo = DatabaseNostrRepository(b.db, repoScope, activeIdentity)
            val syncChatRepo = DatabaseChatRepository(b.db, repoScope, activeIdentity)
            val socketFactory = object : NostrSocketClientFactory {
                override fun create(
                    wssUrl: String,
                    incomingCompressionEnabled: Boolean,
                    onSocketConnectionOpened: SocketConnectionOpenedCallback?,
                    onSocketConnectionClosed: SocketConnectionClosedCallback?,
                    onSocketConnectionReopened: SocketConnectionReopenedCallback?,
                ): NostrSocketClient = object : NostrSocketClient {
                    override val socketUrl: String = wssUrl
                    override val incomingMessages: SharedFlow<NostrIncomingMessage> = incoming.asSharedFlow()
                    override var autoReconnect: Boolean = false
                    override suspend fun close() = Unit
                    override suspend fun ensureSocketConnectionOrThrow() {
                        onSocketConnectionOpened?.invoke(wssUrl)
                    }
                    override suspend fun sendMESSAGE(text: String, ensureSessionBeforeSend: Boolean) {
                        val parsed = runCatching { Json.parseToJsonElement(text).jsonArray }.getOrNull() ?: return
                        if (parsed.firstOrNull()?.jsonPrimitive?.content == "REQ") {
                            val subId = parsed.getOrNull(1)?.jsonPrimitive?.content ?: return
                            vmScope.launch {
                                delay(25)
                                incoming.emit(NostrIncomingMessage.EventMessage(subId, wireNostrEvent))
                                delay(25)
                                incoming.emit(NostrIncomingMessage.EoseMessage(subId))
                            }
                        }
                    }
                    override suspend fun sendAUTH(signedEvent: JsonObject) = Unit
                    override suspend fun sendCLOSE(subscriptionId: String) = Unit
                    override suspend fun sendCOUNT(data: JsonObject): String = "unused"
                    override suspend fun sendEVENT(signedEvent: JsonObject) = Unit
                    override suspend fun sendREQ(subscriptionId: String, data: JsonObject) = Unit
                }
            }
            val relayRepo = object : RelayRepository {
                override suspend fun observePublicKeyRelays(publicKey: String): Flow<List<Relay>> = kotlinx.coroutines.flow.flow {
                    emit(listOf(Relay(publicKey = publicKey, type = "user", url = relayUrl, read = true, write = true)))
                    CompletableDeferred<Unit>().await()
                }
            }
            SynchronizationViewModel(
                activeIdentityStateFlow = activeIdentity,
                nostrRepository = syncNostrRepo,
                chatRepository = syncChatRepo,
                relayRepository = relayRepo,
                scope = vmScope,
                nostrSocketClientFactory = socketFactory,
            )
            activeIdentity.value = bIdentity

            val req = SynchronizeNostrEventRequest(
                purpose = DeviceGroupRouter.DEVICE_GROUP_CATCHUP_PURPOSE,
                status = "pending",
                relayURL = relayUrl,
                level = 0,
                synchronizationFilters = arrayOf(
                    SynchronizationFilter(
                        kinds = arrayOf(GroupEvent.KIND),
                        tags = mapOf("h" to listOf(deviceGroupId)),
                    ),
                ),
                ownerPublicKey = b.owner,
                createdAt = Instant.fromEpochSeconds(b.now),
                updatedAt = Instant.fromEpochSeconds(b.now),
            )
            b.db.synchronizeNostrEventRequestDao().insert(listOf(req))

            withTimeout(15_000) {
                while (true) {
                    val updated = b.db.synchronizeNostrEventRequestDao().getByIds(listOf(req.id)).single()
                    val label = b.router.state.value.otherDevices.firstOrNull { it.slot == aSlot }?.label
                    if (updated.status == "processed" && label == "Pumped Label") break
                    delay(20)
                }
            }
            val finalReq = b.db.synchronizeNostrEventRequestDao().getByIds(listOf(req.id)).single()
            assertEquals("processed", finalReq.status)
            assertNull(finalReq.nostrEventId)
            assertNull(b.db.nostrEventDao().getNostrEventById(renameEvent.id))
        } finally {
            vmScope.cancel()
            repoScope.cancel()
        }
    }

    @Test
    fun poisonedDedupDoesNotFalselyAcceptPreviouslyFailedEventAndRecoversInProcess() = runBlocking<Unit> {
        val account = KeyPair()
        val a = DeviceNode(account)
        val b = DeviceNode(account)
        a.boot()
        b.boot()
        pairAndLink(a, b)

        val deviceGroupId = assertNotNull(b.manager.deviceGroups!!.deviceGroupNostrId())
        val aSlot = assertNotNull(a.router.state.value.ownSlot)

        // Advance A one baseline commit C0 so B has a settled cursor before the gap.
        a.now += 10L
        b.now = a.now
        val beforeC0 = a.acked.size
        assertTrue(a.router.renameDevice(aSlot, "Baseline-0"))
        val c0 = a.acked.drop(beforeC0).filterIsInstance<GroupEvent>().last()
        assertEquals(DeviceGroupRouter.GroupEventIngressResult.HANDLED, b.router.onGroupEventIngress(c0))

        // Generate prerequisite C1 and ahead-of-epoch C2; deliver C2 first to poison processedMessageIds.
        a.now += 10L
        val beforeC1 = a.acked.size
        assertTrue(a.router.renameDevice(aSlot, "Step-1"))
        val c1 = a.acked.drop(beforeC1).filterIsInstance<GroupEvent>().last()

        a.now += 10L
        val beforeC2 = a.acked.size
        assertTrue(a.router.renameDevice(aSlot, "Step-2"))
        val c2 = a.acked.drop(beforeC2).filterIsInstance<GroupEvent>().last()

        b.now = a.now
        assertEquals(DeviceGroupRouter.GroupEventIngressResult.RETRY_LATER, b.router.onGroupEventIngress(c2))
        val afterFirstFail = assertNotNull(b.stores.loadCatchupStates()[deviceGroupId.lowercase()])
        val c2Target = assertNotNull(afterFirstFail.unresolvedEvents.firstOrNull { it.eventId == c2.id })
        assertFalse(c2Target.appliedInMls, "Ahead-of-epoch Failure must record appliedInMls = false")

        // Second delivery of C2 hits manager.inboundProcessor's poisoned processedMessageIds ("already merged"):
        // must NOT falsely settle C2 as accepted and must keep RETRY_LATER + unchanged settledCursorCreatedAt.
        assertEquals(DeviceGroupRouter.GroupEventIngressResult.RETRY_LATER, b.router.onGroupEventIngress(c2))
        val afterDupBeforePrereq = assertNotNull(b.stores.loadCatchupStates()[deviceGroupId.lowercase()])
        assertEquals(c0.createdAt, afterDupBeforePrereq.settledCursorCreatedAt)
        assertTrue(afterDupBeforePrereq.unresolvedEvents.any { it.eventId == c2.id })

        // Deliver prerequisite C1, then replay C2 in-process (no cold restart) via fresh processor fallback.
        assertEquals(DeviceGroupRouter.GroupEventIngressResult.HANDLED, b.router.onGroupEventIngress(c1))
        assertEquals(DeviceGroupRouter.GroupEventIngressResult.HANDLED, b.router.onGroupEventIngress(c2))
        assertEquals("Step-2", b.router.state.value.otherDevices.firstOrNull { it.slot == aSlot }?.label)
        val afterRecovery = assertNotNull(b.stores.loadCatchupStates()[deviceGroupId.lowercase()])
        assertFalse(afterRecovery.unresolvedEvents.any { it.eventId == c2.id })
    }

    @Test
    fun epochAdvancePreservesUnrelatedTargetsAndTimerOnlyCooldownWakesExhaustedCatchup() = runBlocking<Unit> {
        val account = KeyPair()
        val a = DeviceNode(account)
        val b = DeviceNode(account)
        a.boot()
        b.boot()
        pairAndLink(a, b)

        val deviceGroupId = assertNotNull(b.manager.deviceGroups!!.deviceGroupNostrId())
        val aSlot = assertNotNull(a.router.state.value.ownSlot)
        val reqDao = b.db.synchronizeNostrEventRequestDao()

        val forgedSigner = NostrSignerInternal(KeyPair())
        val unrelatedTarget = forgedSigner.sign<GroupEvent>(
            createdAt = b.now - 120L,
            kind = GroupEvent.KIND,
            tags = arrayOf(arrayOf("h", deviceGroupId)),
            content = "dW5yZWxhdGVkLXRhcmdldA==",
        )
        assertEquals(DeviceGroupRouter.GroupEventIngressResult.RETRY_LATER, b.router.onGroupEventIngress(unrelatedTarget))

        // Exhaust retries (3) so state moves into cooldown with retryNeeded = false.
        listOf(60L, 300L, 900L).forEach { waitSecs ->
            b.router.tick()
            reqDao.getAll()
                .filter { it.purpose == DeviceGroupRouter.DEVICE_GROUP_CATCHUP_PURPOSE && it.status == "pending" }
                .forEach { reqDao.upsert(it.copy(status = "complete")) }
            b.now += waitSecs
        }
        b.router.tick()
        val cooldownState = assertNotNull(b.stores.loadCatchupStates()[deviceGroupId.lowercase()])
        assertFalse(cooldownState.retryNeeded)
        assertTrue(cooldownState.exhaustedEvents.any { it.eventId == unrelatedTarget.id })

        // Timer-only tick before cooldown expires does nothing; once now >= nextRetryAt, tick() wakes catch-up!
        val countBeforeExpiry = reqDao.getAll().count { it.purpose == DeviceGroupRouter.DEVICE_GROUP_CATCHUP_PURPOSE }
        b.now = cooldownState.nextRetryAt
        b.router.tick()
        val countAfterExpiry = reqDao.getAll().count { it.purpose == DeviceGroupRouter.DEVICE_GROUP_CATCHUP_PURPOSE }
        assertEquals(countBeforeExpiry + 1, countAfterExpiry, "Timer-only tick at cooldown expiry must dispatch recovery REQ")
        reqDao.getAll()
            .filter { it.purpose == DeviceGroupRouter.DEVICE_GROUP_CATCHUP_PURPOSE && it.status == "pending" }
            .forEach { reqDao.upsert(it.copy(status = "complete")) }

        // Put state back into cooldown after that final retry attempt finishes, then add another target
        // on a DIFFERENT epoch -> sameEpoch=false must preserve BOTH prior exhausted targets and new targets.
        b.now += 900L
        b.router.tick()
        val secondCooldown = assertNotNull(b.stores.loadCatchupStates()[deviceGroupId.lowercase()])
        assertFalse(secondCooldown.retryNeeded)
        assertTrue(secondCooldown.exhaustedEvents.any { it.eventId == unrelatedTarget.id })

        a.now = b.now + 10L
        val beforeRename = a.acked.size
        assertTrue(a.router.renameDevice(aSlot, "Epoch-Bump"))
        val epochBump = a.acked.drop(beforeRename).filterIsInstance<GroupEvent>().last()
        // Advance B's epoch directly via manager without going through onGroupEventIngress so recordRetryableCatchupLocked sees sameEpoch=false.
        b.manager.groupManager.let {
            b.router.onGroupEventIngress(epochBump)
        }
        val secondTarget = forgedSigner.sign<GroupEvent>(
            createdAt = b.now - 30L,
            kind = GroupEvent.KIND,
            tags = arrayOf(arrayOf("h", deviceGroupId)),
            content = "c2Vjb25kLXRhcmdldA==",
        )
        // Corrupt/desync stored epochAtArm on disk to older epoch to exercise sameEpoch=false inside recordRetryableCatchupLocked directly.
        b.stores.updateCatchupState(deviceGroupId) { st ->
            st?.copy(
                retryNeeded = false,
                epochAtArm = (st.epochAtArm ?: 1L) - 1L,
                exhaustedEvents = listOf(PendingCatchupTarget(unrelatedTarget.id, unrelatedTarget.createdAt)),
                unresolvedEvents = emptyList(),
            )
        }
        assertEquals(DeviceGroupRouter.GroupEventIngressResult.RETRY_LATER, b.router.onGroupEventIngress(secondTarget))
        val preservedState = assertNotNull(b.stores.loadCatchupStates()[deviceGroupId.lowercase()])
        assertTrue(preservedState.retryNeeded)
        assertTrue(preservedState.unresolvedEvents.any { it.eventId == unrelatedTarget.id })
        assertTrue(preservedState.unresolvedEvents.any { it.eventId == secondTarget.id })
        assertTrue(preservedState.exhaustedEvents.isEmpty())
    }

    @Test
    fun unauthenticatedFloodDoesNotEvictPriorityTargetsAndCapsAttempt1Lookback() = runBlocking<Unit> {
        val account = KeyPair()
        val a = DeviceNode(account)
        val b = DeviceNode(account)
        a.boot()
        b.boot()
        pairAndLink(a, b)

        val deviceGroupId = assertNotNull(b.manager.deviceGroups!!.deviceGroupNostrId())
        val aSlot = assertNotNull(a.router.state.value.ownSlot)
        val reqDao = b.db.synchronizeNostrEventRequestDao()
        val forgedSigner = NostrSignerInternal(KeyPair())

        // 1. Without a settled cursor or authenticated target, an unauthenticated backdated h-tag event
        //    from 5 days ago must be clamped to <= 3600s lookback on Attempt 1.
        val backdatedSpam = forgedSigner.sign<GroupEvent>(
            createdAt = b.now - 5 * 24 * 60 * 60L,
            kind = GroupEvent.KIND,
            tags = arrayOf(arrayOf("h", deviceGroupId)),
            content = "YmFja2RhdGVkLXNwYW0=",
        )
        assertEquals(DeviceGroupRouter.GroupEventIngressResult.RETRY_LATER, b.router.onGroupEventIngress(backdatedSpam))
        b.router.tick()
        val attempt1Req = reqDao.getAll().last { it.purpose == DeviceGroupRouter.DEVICE_GROUP_CATCHUP_PURPOSE }
        val attempt1Since = assertNotNull(attempt1Req.synchronizationFilters.single().since?.epochSeconds)
        assertTrue(
            attempt1Since >= b.now - 3600L - 5L,
            "Unauthenticated Attempt 1 lookback ($attempt1Since) must be bounded to <= 3600s+skew before widening",
        )
        reqDao.upsert(attempt1Req.copy(status = "complete"))

        // 2. Reset catchup cleanly, seed a priority capacityDeferred target + an outerAuthenticated
        //    target, then flood 70 unauthenticated spam events and verify priority targets survive and
        //    earliestSpamAt is captured in fallbackSince.
        b.stores.clearPendingCatchupSince(deviceGroupId)
        b.now += 100L
        a.now = b.now
        val beforeRenameCommit = a.acked.size
        assertTrue(a.router.renameDevice(aSlot, "Priority-Epoch"))
        val aRenameEvent = a.acked.drop(beforeRenameCommit).filterIsInstance<GroupEvent>().last()
        val beforeCompetingB = b.acked.size
        assertTrue(b.router.renameDevice(assertNotNull(b.router.state.value.ownSlot), "B-Local"))
        assertTrue(beforeCompetingB >= 0)
        // Delivering aRenameEvent at the SAME pre-B epoch triggers CommitPending ("commit held for convergence"):
        // outer decryption succeeded (outerAuthenticated = true) while still retryable (appliedInMls = false)!
        assertEquals(DeviceGroupRouter.GroupEventIngressResult.RETRY_LATER, b.router.onGroupEventIngress(aRenameEvent))
        assertTrue(
            b.stores.loadCatchupStates()[deviceGroupId.lowercase()]
                ?.unresolvedEvents
                ?.any { it.eventId == aRenameEvent.id && it.outerAuthenticated && !it.appliedInMls } == true,
        )

        val capTargetId = "d".repeat(64)
        b.stores.updateCatchupState(deviceGroupId) { prev ->
            prev?.copy(
                unresolvedEvents = listOf(
                    PendingCatchupTarget(capTargetId, b.now - 30L, capacityDeferred = true),
                ) + prev.unresolvedEvents,
            )
        }

        val earliestSpamAt = b.now - 4 * 24 * 60 * 60L
        for (i in 0 until 70) {
            val ts = earliestSpamAt + i
            val spam = forgedSigner.sign<GroupEvent>(
                createdAt = ts,
                kind = GroupEvent.KIND,
                tags = arrayOf(arrayOf("h", deviceGroupId)),
                content = "c3BhbS0kaQ==",
            )
            assertEquals(DeviceGroupRouter.GroupEventIngressResult.RETRY_LATER, b.router.onGroupEventIngress(spam))
        }
        val afterFlood = assertNotNull(b.stores.loadCatchupStates()[deviceGroupId.lowercase()])
        assertEquals(DeviceGroupStores.MAX_CATCHUP_TRACKED_IDS, afterFlood.unresolvedEvents.size)
        assertTrue(afterFlood.unresolvedEvents.any { it.eventId == capTargetId && it.capacityDeferred })
        assertTrue(afterFlood.unresolvedEvents.any { it.eventId == aRenameEvent.id && it.outerAuthenticated })
        assertEquals(earliestSpamAt, afterFlood.fallbackSince)
    }

    @Test
    fun inviteMemberPreReservesRoomAdmissionBeforeCommitAndSurvivesPostCommitDeferral() = runBlocking<Unit> {
        val account = KeyPair()
        val aDir = tempFolder.newFolder("invite-reserve-a")
        JvmKeyStore.lock()
        JvmKeyStore.unlock("phase3a-test".toCharArray(), aDir)
        val a = DeviceNode(account, dbDir = aDir, maxCriticalOutboxShards = 1)
        val b = DeviceNode(account)
        a.boot()
        b.boot()
        pairAndLink(a, b)
        val bOffset = b.acked.size
        b.router.tick()
        exchangeDeviceTraffic(b, a, bOffset)

        val bobPeer = KeyPair()
        val bobNode = DeviceNode(bobPeer)
        bobNode.boot()
        val bobKp = seedPeerProfileAndKeyPackage(a, bobNode.owner, currentProfileKeyPackageEventFor(bobPeer))

        val carolPeer = KeyPair()
        val carolNode = DeviceNode(carolPeer)
        carolNode.boot()
        val carolKp = seedPeerProfileAndKeyPackage(a, carolNode.owner, currentProfileKeyPackageEventFor(carolPeer))

        val roomId = a.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Pre-Reserve Room",
            creator = account,
            peerPublicKey = bobNode.owner,
            peerKeyPackage = bobKp,
            relays = listOf("wss://relay.invalid"),
        )
        val localRoom = assertNotNull(a.db.chatRoomDao().findChatRoomById(roomId))

        // Part A: when room-admission storage is full BEFORE inviteMember runs, inviteMember must
        // fail closed BEFORE committing the Room/MLS transaction, keeping Carol out and recording announceInviteFailed.
        a.stores.maxPendingRoomAdmissionShards = 1
        for (i in 0 until DeviceGroupStores.MAX_PENDING_ROOM_ADMISSIONS_PER_SHARD) {
            val rid = (i + 1).toString(16).padStart(64, '0')
            assertTrue(a.stores.enqueuePendingRoomAdmission(PendingRoomAdmission(rid, founded = false)))
        }
        val err = runCatching {
            a.chatRepository.inviteMember(localRoom, carolNode.owner, carolKp)
        }.exceptionOrNull()
        assertNotNull(err, "inviteMember must fail closed before DB/MLS commit when admission store is full")
        assertFalse(
            a.db.participantDao().findParticipantsByChatRoomId(roomId).any {
                it.participantPublicKey.equals(carolNode.owner, ignoreCase = true)
            },
            "Rolled-back inviteMember must not commit Carol to Participant table",
        )
        assertTrue(
            a.db.chatMessageDao().getChatMessagesByChatRoomId(roomId).any {
                it.chatMessage.messageType == ChatMessage.TYPE_MEMBER_INVITE_FAILED
            },
            "Pre-commit invite refusal should still record announceInviteFailed banner",
        )

        // Part B: unblock 1 slot on shard 0, inject a post-commit critical outbox persist failure, and
        // verify BOTH createMlsDirectMessage AND inviteMember commit cleanly without throwing post-commit
        // (zero false announceInviteFailed) while keeping PendingRoomAdmission durable for tick() replay!
        val lastDummyRid = DeviceGroupStores.MAX_PENDING_ROOM_ADMISSIONS_PER_SHARD.toString(16).padStart(64, '0')
        a.stores.removePendingRoomAdmission(lastDummyRid)
        a.router.beforeRoomAdmittedPrepareHookForTest = {
            throw IllegalStateException("simulated post-commit admission prepare error")
        }

        val bob2Kp = seedPeerProfileAndKeyPackage(a, bobNode.owner, currentProfileKeyPackageEventFor(bobPeer))
        val room2Id = a.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Post-Commit Deferred Room",
            creator = account,
            peerPublicKey = bobNode.owner,
            peerKeyPackage = bob2Kp,
            relays = listOf("wss://relay.invalid"),
        )
        val localRoom2 = assertNotNull(a.db.chatRoomDao().findChatRoomById(room2Id))
        assertTrue(
            a.stores.hasPendingRoomAdmission(localRoom2.routingId),
            "createMlsDirectMessage must keep pre-reserved PendingRoomAdmission queued on post-commit failure",
        )

        val failBannerCountBefore = a.db.chatMessageDao().getChatMessagesByChatRoomId(room2Id).count {
            it.chatMessage.messageType == ChatMessage.TYPE_MEMBER_INVITE_FAILED
        }
        a.chatRepository.inviteMember(localRoom2, carolNode.owner, carolKp)

        assertTrue(
            a.db.participantDao().findParticipantsByChatRoomId(room2Id).any {
                it.participantPublicKey.equals(carolNode.owner, ignoreCase = true)
            },
            "Carol must be committed after pre-reserved inviteMember succeeds",
        )
        val failBannerCountAfter = a.db.chatMessageDao().getChatMessagesByChatRoomId(room2Id).count {
            it.chatMessage.messageType == ChatMessage.TYPE_MEMBER_INVITE_FAILED
        }
        assertEquals(
            expected = failBannerCountBefore,
            actual = failBannerCountAfter,
            message = "Post-commit outbox deferral must NOT trigger false announceInviteFailed message",
        )
        assertTrue(
            a.stores.hasPendingRoomAdmission(localRoom2.routingId),
            "Durable PendingRoomAdmission must remain queued for tick() replay",
        )

        a.router.beforeRoomAdmittedPrepareHookForTest = null
        a.router.tick()
        assertFalse(a.stores.hasPendingRoomAdmission(localRoom2.routingId))
    }

    @Test
    fun catchupV2SnapshotDecodesCleanlyAndUpgradesToV4() = runBlocking<Unit> {
        val account = KeyPair()
        val b = DeviceNode(account)
        b.boot()

        val gid = "e".repeat(64)
        val writer = TlsWriter()
        writer.putUint16(2) // v2
        writer.putUint32(1L) // 1 group entry
        writer.putOpaque2(gid.encodeToByteArray())
        writer.putUint8(15) // retryNeeded + settledCursor + fallbackSince + epochAtArm
        writer.putUint64(1_000L) // settledCursorCreatedAt
        writer.putUint64(900L) // fallbackSince
        writer.putUint64(3L) // epochAtArm
        writer.putUint32(2L) // consecutiveFailures
        writer.putUint64(1_500L) // nextRetryAt
        writer.putUint64(1_200L) // dispatchedAt
        writer.putUint16(1) // activeRequestIds
        writer.putOpaque2("req-1".encodeToByteArray())
        writer.putUint16(1) // blockedEventIds
        writer.putOpaque2("blk-1".encodeToByteArray())
        writer.putUint16(1) // exhaustedEventIds
        writer.putOpaque2("exh-1".encodeToByteArray())

        b.db.marmotDeviceGroupBlobDao().upsert(
            MarmotDeviceGroupBlob(b.owner, "pending_catchup_since", writer.toByteArray()),
        )
        b.stores.preflightRecovery(allowCanonicalizationWrite = false)
        val loaded = assertNotNull(b.stores.loadCatchupStates()[gid])
        assertEquals(1_000L, loaded.settledCursorCreatedAt)
        assertEquals(900L, loaded.fallbackSince)
        assertEquals(3L, loaded.epochAtArm)
        assertEquals(2, loaded.consecutiveFailures)
        assertEquals(listOf("req-1"), loaded.activeRequestIds)
        assertEquals(listOf(PendingCatchupTarget("blk-1", 900L)), loaded.unresolvedEvents)
        assertEquals(listOf(PendingCatchupTarget("exh-1", 900L)), loaded.exhaustedEvents)

        // Updating upgrades stored snapshot cleanly to v4.
        b.stores.updateCatchupState(gid) { prev ->
            prev?.copy(
                unresolvedEvents = listOf(PendingCatchupTarget("blk-1", 900L, appliedInMls = true)),
            )
        }
        val upgraded = assertNotNull(b.stores.loadCatchupStates()[gid])
        assertEquals(listOf(PendingCatchupTarget("blk-1", 900L, appliedInMls = true)), upgraded.unresolvedEvents)
    }
}
